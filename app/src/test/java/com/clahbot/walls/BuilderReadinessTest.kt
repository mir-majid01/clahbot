package com.clahbot.walls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4.3 Stage 5 — builder states are explicit and non-overlapping, helpers
 * are never counted as regular builders, and anything unknown fails closed.
 */
class BuilderReadinessTest {

    private val now = 50_000L

    private fun report(
        free: Int? = 2,
        total: Int? = 4,
        busy: Int? = 2,
        detected: Boolean = true,
        evidence: String = WallBuilderState.EVIDENCE_LIVE,
        confidence: Float = 0.9f,
        goblin: Boolean = false,
        goblinKnown: Boolean = true,
        apprentice: Boolean = false,
        bob: Boolean = false,
        at: Long = now,
    ) = AutoWallsScanReport(
        at = at,
        builderDetected = detected,
        builderFree = free,
        builderTotal = total,
        builderBusy = busy,
        builderGoblinOffer = goblin,
        builderGoblinKnown = goblinKnown,
        builderApprentice = apprentice,
        builderBob = bob,
        builderConfidence = confidence,
        builderEvidence = evidence,
    )

    @Test
    fun `a live reading with a free regular builder is available`() {
        val model = BuilderModels.from(report(), now)

        assertEquals(BuilderReadiness.AVAILABLE, model.state)
        assertTrue(model.canUpgrade)
        assertEquals("2/4 regular builder(s) free", model.reason)
    }

    @Test
    fun `zero free regular builders is busy`() {
        val model = BuilderModels.from(report(free = 0, busy = 4), now)

        assertEquals(BuilderReadiness.BUSY, model.state)
        assertFalse(model.canUpgrade)
        assertTrue(model.reason.contains("0/4"))
    }

    @Test
    fun `no evidence is unknown, never busy and never available`() {
        val model = BuilderModels.from(
            report(evidence = WallBuilderState.EVIDENCE_NONE),
            now,
        )

        assertEquals(BuilderReadiness.UNKNOWN, model.state)
        assertFalse(model.canUpgrade)
        assertTrue(model.reason.contains("no live builder reading"))
    }

    @Test
    fun `an unreadable strip is unknown`() {
        val model = BuilderModels.from(report(free = null, total = null, busy = null, detected = false), now)

        assertEquals(BuilderReadiness.UNKNOWN, model.state)
        assertFalse(model.canUpgrade)
    }

    @Test
    fun `a low confidence reading is unknown`() {
        val model = BuilderModels.from(report(confidence = 0.5f), now)

        assertEquals(BuilderReadiness.UNKNOWN, model.state)
        assertFalse(model.canUpgrade)
        assertTrue(model.reason.contains("confidence"))
    }

    @Test
    fun `an old reading is stale, not silently reused`() {
        val model = BuilderModels.from(
            report(at = now - BuilderModels.MAX_AGE_MS - 1L),
            now,
        )

        assertEquals(BuilderReadiness.STALE, model.state)
        assertFalse(model.canUpgrade)
        assertTrue(model.reason.contains("scan again"))
    }

    @Test
    fun `a future timestamp is stale and fail-closed`() {
        val model = BuilderModels.from(report(at = now + 1_000L), now)

        assertEquals(BuilderReadiness.STALE, model.state)
        assertFalse(model.canUpgrade)
    }

    @Test
    fun `goblin apprentice and BOB are named helpers, never counted`() {
        val model = BuilderModels.from(
            report(free = 2, total = 4, goblin = true, apprentice = true, bob = true),
            now,
        )

        assertEquals(BuilderReadiness.AVAILABLE, model.state)
        assertEquals(2, model.free)
        assertEquals(4, model.total)
        assertEquals(
            listOf("Goblin Builder", "Builder's Apprentice", "BOB"),
            model.helpersExcluded(),
        )
    }

    @Test
    fun `a goblin offer alone cannot create a free regular builder`() {
        val model = BuilderModels.from(
            report(free = 0, busy = 4, goblin = true),
            now,
        )

        assertEquals(BuilderReadiness.BUSY, model.state)
        assertFalse(model.canUpgrade)
        assertTrue(model.helpersExcluded().contains("Goblin Builder"))
    }

    @Test
    fun `a retained reading is still available and says so`() {
        val model = BuilderModels.from(
            report(evidence = WallBuilderState.EVIDENCE_RETAINED),
            now,
        )

        assertEquals(BuilderReadiness.AVAILABLE, model.state)
        assertTrue(model.reason.contains("retained reading"))
    }
}
