package com.clahbot.walls

import com.clahbot.walls.BuilderDetection.Reading
import com.clahbot.walls.BuilderDetection.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Builder-evidence retention (Round 3.5 Next Update).
 *
 * A validated builder count must survive scrolling and later unreadable
 * captures. Only a genuine contradiction may retire it; an uncertain follow-up
 * is reported as retained evidence with its age, never as a fresh count and
 * never as "uncertain".
 */
class WallBuilderStateTest {

    private fun reading(
        free: Int = 1,
        total: Int = 6,
        confidence: Float = 0.9f,
        status: Status = Status.AVAILABLE,
        goblin: Boolean = false,
        goblinKnown: Boolean = false,
        apprentice: Boolean = false,
        bob: Boolean = false,
    ): Reading = Reading(
        status = status,
        freeBuilders = free,
        totalBuilders = total,
        busyBuilders = total - free,
        goblinBuilderOffer = goblin,
        goblinOfferKnown = goblinKnown,
        builderApprenticeHelper = apprentice,
        bOBDetected = bob,
        confidence = confidence,
    )

    private val uncertain = Reading(status = Status.UNCERTAIN, confidence = 0f)

    @Test
    fun `a validated reading becomes the baseline`() {
        val now = 1_000_000L
        val folded = WallBuilderState.fold(reading(free = 2, total = 6), null, now)

        assertEquals(WallBuilderState.EVIDENCE_LIVE, folded.evidence)
        assertEquals(2, folded.reading.freeBuilders)
        assertEquals(6, folded.reading.totalBuilders)
        assertNotNull(folded.baseline)
        assertEquals(now, folded.baseline!!.at)
        assertEquals("", folded.age)
    }

    @Test
    fun `an uncertain follow-up never erases a validated count`() {
        val at = 1_000_000L
        val baseline = WallBuilderState.baselineOf(reading(free = 1, total = 6), at)!!

        val folded = WallBuilderState.fold(
            uncertain,
            baseline,
            now = at + 45_000L,
        )

        assertEquals(WallBuilderState.EVIDENCE_RETAINED, folded.evidence)
        assertEquals("45s ago", folded.age)
        assertSameBaseline(baseline, folded.baseline)
        // The retained reading still answers the question instead of showing
        // "uncertain" just because this scan could not re-read the strip.
        assertEquals(1, folded.reading.freeBuilders)
        assertEquals(6, folded.reading.totalBuilders)
        assertEquals(Status.AVAILABLE, folded.reading.status)
    }

    @Test
    fun `a low-confidence follow-up retains the high-confidence reading`() {
        val at = 1_000_000L
        val baseline = WallBuilderState.baselineOf(reading(free = 2, total = 6, confidence = 0.9f), at)!!

        val folded = WallBuilderState.fold(
            reading(free = 2, total = 6, confidence = 0.4f),
            baseline,
            now = at + 10_000L,
        )

        assertEquals(WallBuilderState.EVIDENCE_RETAINED, folded.evidence)
        assertEquals(0.9f, folded.reading.confidence, 0.0001f)
        assertSameBaseline(baseline, folded.baseline)
    }

    @Test
    fun `a new validated reading replaces the baseline`() {
        val baseline = WallBuilderState.baselineOf(reading(free = 1, total = 6), 1_000L)!!
        val folded = WallBuilderState.fold(reading(free = 3, total = 6), baseline, 2_000L)

        assertEquals(WallBuilderState.EVIDENCE_LIVE, folded.evidence)
        assertEquals(3, folded.reading.freeBuilders)
        val updated = folded.baseline!!
        assertEquals(3, updated.free)
        assertEquals(2_000L, updated.at)
    }

    @Test
    fun `a genuine contradiction degrades to uncertain instead of keeping a stale count`() {
        val baseline = WallBuilderState.baselineOf(reading(free = 1, total = 6), 1_000L)!!
        val folded = WallBuilderState.fold(uncertain, baseline, 2_000L, contradiction = true)

        assertEquals(WallBuilderState.EVIDENCE_NONE, folded.evidence)
        assertNull(folded.baseline)
        assertEquals(Status.UNCERTAIN, folded.reading.status)
        assertNull(folded.reading.freeBuilders)
    }

    @Test
    fun `with no baseline an uncertain reading stays uncertain`() {
        val folded = WallBuilderState.fold(uncertain, null, 5_000L)

        assertEquals(WallBuilderState.EVIDENCE_NONE, folded.evidence)
        assertEquals(Status.UNCERTAIN, folded.reading.status)
        assertNull(folded.baseline)
    }

    @Test
    fun `apprentice and BOB stay separate from the regular builder count`() {
        val baseline = WallBuilderState.baselineOf(
            reading(free = 1, total = 6, apprentice = true, bob = true),
            1_000L,
        )!!

        assertTrue(baseline.apprentice)
        assertTrue(baseline.bob)
        assertEquals(1, baseline.free)

        val retained = WallBuilderState.fold(uncertain, baseline, 2_000L)
        assertTrue(retained.reading.builderApprenticeHelper)
        assertTrue(retained.reading.bOBDetected)
        assertEquals(1, retained.reading.freeBuilders)
        assertEquals(6, retained.reading.totalBuilders)
    }

    @Test
    fun `a text-only goblin sighting never invents an offer`() {
        // The scanner passes goblinKnown=false when only text was seen. The
        // baseline must keep the question unanswered rather than claim yes.
        val baseline = WallBuilderState.baselineOf(
            reading(free = 0, total = 6, goblin = false, goblinKnown = false),
            1_000L,
        )!!
        assertFalse(baseline.goblinKnown)
        assertFalse(baseline.goblinOffer)
    }

    @Test
    fun `a reading below the authorization confidence is not a baseline`() {
        assertNull(WallBuilderState.baselineOf(reading(confidence = 0.5f), 1_000L))
    }

    @Test
    fun `the age label degrades from seconds to minutes to hours`() {
        val at = 10_000_000L
        assertEquals("5s ago", WallBuilderState.ageLabel(at, at + 5_000L))
        assertEquals("2m ago", WallBuilderState.ageLabel(at, at + 125_000L))
        assertEquals("3h ago", WallBuilderState.ageLabel(at, at + 3 * 3_600_000L))
        assertEquals("unknown age", WallBuilderState.ageLabel(0L, at))
    }

    private fun assertSameBaseline(expected: BuilderBaseline, actual: BuilderBaseline?) {
        assertEquals(expected.free, actual?.free)
        assertEquals(expected.total, actual?.total)
        assertEquals(expected.at, actual?.at)
        assertEquals(expected.confidence, actual?.confidence ?: 0f, 0.0001f)
    }
}
