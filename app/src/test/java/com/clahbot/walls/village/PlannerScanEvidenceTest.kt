package com.clahbot.walls.village

import com.clahbot.walls.ScanOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The planner's authorization gate: identity + completeness + freshness.
 * Pure JVM tests — no Android, no device, no gestures.
 */
class PlannerScanEvidenceTest {

    private val now = 1_700_000_000_000L
    private val activeTag = "#QP2YG0JRJ"

    private fun evidence(
        profileTag: String? = "#QP2YG0JRJ",
        atMillis: Long = now - 1_000L,
        outcome: ScanOutcome = ScanOutcome.ROWS_DETECTED,
        captured: Boolean = true,
        bottomReached: Boolean = true,
        rows: Int = 12,
        identifiedRows: Int = 10,
    ) = PlannerScanEvidence(
        scanId = 7L,
        atMillis = atMillis,
        profileTag = profileTag,
        outcome = outcome,
        captured = captured,
        bottomReached = bottomReached,
        rows = rows,
        identifiedRows = identifiedRows,
    )

    @Test
    fun `matching fresh complete scan authorizes a plan`() {
        val scan = evidence()
        assertTrue(scan.profileMatches(activeTag))
        assertTrue(scan.isComplete)
        assertFalse(scan.isStale(now))
        assertTrue(scan.authorizesPlan(activeTag, now))
        assertNull(scan.refusalReason(activeTag, now))
    }

    @Test
    fun `player tags are compared after normalization`() {
        val scan = evidence(profileTag = "qp2yg0jrj")
        assertTrue(scan.profileMatches(activeTag))
        assertTrue(scan.authorizesPlan("#qp2yg0jrj", now))
    }

    @Test
    fun `scan without identity never authorizes`() {
        val scan = evidence(profileTag = null)
        assertFalse(scan.profileMatches(activeTag))
        assertFalse(scan.authorizesPlan(activeTag, now))
        assertTrue(scan.refusalReason(activeTag, now)!!.contains("no recorded account identity"))
    }

    @Test
    fun `scan from another account never authorizes`() {
        val scan = evidence(profileTag = "#LGU09RPC9")
        assertFalse(scan.profileMatches(activeTag))
        assertFalse(scan.authorizesPlan(activeTag, now))
        assertTrue(scan.refusalReason(activeTag, now)!!.contains("Nothing from it will be applied"))
    }

    @Test
    fun `no active profile never authorizes`() {
        assertFalse(evidence().authorizesPlan(null, now))
    }

    @Test
    fun `scan at the freshness boundary is still fresh`() {
        val scan = evidence(atMillis = now - PlannerScanEvidence.STALE_AFTER_MILLIS)
        assertFalse(scan.isStale(now))
        assertTrue(scan.authorizesPlan(activeTag, now))
    }

    @Test
    fun `scan older than the freshness window is stale and refused`() {
        val scan = evidence(atMillis = now - PlannerScanEvidence.STALE_AFTER_MILLIS - 1L)
        assertTrue(scan.isStale(now))
        assertFalse(scan.authorizesPlan(activeTag, now))
        assertTrue(scan.refusalReason(activeTag, now)!!.contains("run a new scan"))
    }

    @Test
    fun `missing timestamp counts as stale`() {
        val scan = evidence(atMillis = 0L)
        assertTrue(scan.isStale(now))
        assertFalse(scan.authorizesPlan(activeTag, now))
    }

    @Test
    fun `partial scan cannot authorize even when fresh and matched`() {
        val scan = evidence(outcome = ScanOutcome.PARTIAL_SCAN, bottomReached = false)
        assertFalse(scan.isComplete)
        assertFalse(scan.authorizesPlan(activeTag, now))
        assertTrue(scan.refusalReason(activeTag, now)!!.contains("bottom"))
    }

    @Test
    fun `swipe abort cannot authorize`() {
        val scan = evidence(outcome = ScanOutcome.SCREEN_ABORT, bottomReached = false)
        assertFalse(scan.authorizesPlan(activeTag, now))
    }

    @Test
    fun `uncaptured frame cannot authorize`() {
        val scan = evidence(captured = false, rows = 0)
        assertFalse(scan.authorizesPlan(activeTag, now))
        assertTrue(scan.refusalReason(activeTag, now)!!.contains("did not capture"))
    }

    @Test
    fun `verified empty bottom-proven scan authorizes an empty plan`() {
        val scan = evidence(outcome = ScanOutcome.VERIFIED_EMPTY, rows = 0, identifiedRows = 0)
        assertTrue(scan.authorizesPlan(activeTag, now))
    }

    @Test
    fun `age labels stay short and readable`() {
        assertEquals("just now", PlannerScanEvidence.ageLabel(now - 2_000L, now))
        assertEquals("42s ago", PlannerScanEvidence.ageLabel(now - 42_000L, now))
        assertEquals("3m ago", PlannerScanEvidence.ageLabel(now - 3L * 60_000L, now))
        assertEquals("2h ago", PlannerScanEvidence.ageLabel(now - 2L * 3_600_000L, now))
        assertEquals("4d ago", PlannerScanEvidence.ageLabel(now - 4L * 86_400_000L, now))
        assertEquals("unknown", PlannerScanEvidence.ageLabel(0L, now))
    }
}
