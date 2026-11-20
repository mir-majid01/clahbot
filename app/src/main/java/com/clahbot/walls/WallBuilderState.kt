package com.clahbot.walls

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The last VALIDATED builder reading, with its own capture time and confidence.
 *
 * The device recordings show a genuine `1/6 free · 5 busy` read followed, a few
 * seconds later, by "Builders: uncertain" on a screen where the strip had not
 * changed. The cause was simple: every scan started from scratch, an unreadable
 * follow-up frame produced an UNCERTAIN reading, and the panel replaced the good
 * reading with it.
 *
 * This holder keeps the last decisive reading and folds later samples into it:
 *
 *  - a decisive reading replaces the baseline;
 *  - two decisive but contradictory readings degrade to UNCERTAIN (a genuine
 *    contradiction — the strip really did change or the OCR is lying);
 *  - an UNCERTAIN follow-up NEVER erases the baseline. The baseline is returned
 *    with evidence `"retained"` and its original age, so the panel can say how
 *    fresh it is instead of pretending it just read it;
 *  - only when there is no baseline at all is the answer `"none"`/UNCERTAIN.
 *
 * It is pure: persistence is the repository's job, wiring is the scanner's.
 */
data class BuilderBaseline(
    val free: Int,
    val total: Int,
    val busy: Int,
    val goblinOffer: Boolean,
    val goblinKnown: Boolean,
    /** Builder's Apprentice seen on the same validated frame. */
    val apprentice: Boolean = false,
    /** BOB seen on the same validated frame. */
    val bob: Boolean = false,
    val confidence: Float,
    val at: Long,
    /** Where the reading came from ("builder strip", "retained", ...). */
    val evidence: String = "builder strip",
) {
    fun toReading(): BuilderDetection.Reading = BuilderDetection.Reading(
        status = if (free > 0) BuilderDetection.Status.AVAILABLE else BuilderDetection.Status.NONE_AVAILABLE,
        freeBuilders = free,
        totalBuilders = total,
        busyBuilders = busy,
        goblinBuilderOffer = goblinOffer,
        goblinOfferKnown = goblinKnown,
        builderApprenticeHelper = apprentice,
        bOBDetected = bob,
        confidence = confidence,
    )
}

object WallBuilderState {

    /** Evidence labels the panel/log may show. */
    const val EVIDENCE_LIVE = "live"
    const val EVIDENCE_RETAINED = "retained"
    const val EVIDENCE_NONE = "none"

    data class Folded(
        val reading: BuilderDetection.Reading,
        val baseline: BuilderBaseline?,
        val evidence: String,
        /** Human-readable age of a retained reading, empty when live/none. */
        val age: String = "",
    )

    /** A reading that may become the baseline: it answered the question. */
    fun isUsable(reading: BuilderDetection.Reading): Boolean =
        reading.status != BuilderDetection.Status.UNCERTAIN &&
            reading.freeBuilders != null &&
            reading.totalBuilders != null &&
            reading.confidence >= BuilderDetection.MIN_CONFIDENCE_TO_AUTHORIZE

    /** Turns a usable reading into a baseline, or null when it is not usable. */
    fun baselineOf(reading: BuilderDetection.Reading, at: Long): BuilderBaseline? {
        if (!isUsable(reading)) return null
        return BuilderBaseline(
            free = reading.freeBuilders!!,
            total = reading.totalBuilders!!,
            busy = reading.busyBuilders ?: (reading.totalBuilders - reading.freeBuilders).coerceAtLeast(0),
            goblinOffer = reading.goblinBuilderOffer,
            goblinKnown = reading.goblinOfferKnown,
            apprentice = reading.builderApprenticeHelper,
            bob = reading.bOBDetected,
            confidence = reading.confidence,
            at = at,
            evidence = "builder strip",
        )
    }

    /**
     * Folds this scan's reading into the persisted baseline.
     *
     * @param current the reading this scan produced (already majority-folded).
     * @param previous the last validated baseline, or null when none is stored.
     * @param now current time in millis.
     * @param contradiction true when this scan produced two decisive but
     *   different readings; the caller sets it after [BuilderDetection.majority]
     *   has already degraded the reading to UNCERTAIN.
     */
    fun fold(
        current: BuilderDetection.Reading,
        previous: BuilderBaseline?,
        now: Long,
        contradiction: Boolean = false,
    ): Folded {
        if (isUsable(current)) {
            val baseline = baselineOf(current, now)
            return Folded(current, baseline, EVIDENCE_LIVE)
        }
        if (previous != null && !contradiction) {
            return Folded(
                reading = previous.toReading(),
                baseline = previous,
                evidence = EVIDENCE_RETAINED,
                age = ageLabel(previous.at, now),
            )
        }
        return Folded(
            reading = BuilderDetection.Reading(status = BuilderDetection.Status.UNCERTAIN),
            baseline = null,
            evidence = EVIDENCE_NONE,
        )
    }

    /** "12s ago" / "3m ago" — enough to see a retained count is not live. */
    fun ageLabel(at: Long, now: Long): String {
        if (at <= 0L) return "unknown age"
        val seconds = ((now - at).coerceAtLeast(0L) / 1000L)
        return when {
            seconds < 60 -> "${seconds}s ago"
            seconds < 3600 -> "${seconds / 60}m ago"
            else -> "${seconds / 3600}h ago"
        }
    }

    /** Clock label for a persisted baseline, for the log. */
    fun clock(at: Long): String =
        if (at <= 0L) "-" else SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at))
}
