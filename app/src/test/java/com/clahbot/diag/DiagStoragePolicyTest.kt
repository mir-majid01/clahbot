package com.clahbot.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The diagnostic storage limits.
 *
 * A diagnostic run writes screenshots of the player's game, so the limits have
 * to hold by construction: a too-large image is refused, the session cannot
 * grow past its budget, and old sessions are evicted.
 */
class DiagStoragePolicyTest {

    @Test
    fun `an image larger than the edge limit is scaled down`() {
        val policy = DiagStoragePolicy(maxImageEdgePx = 1280)

        val factor = policy.scaleFor(2720, 1224)

        assertTrue("expected a scale below 1, was $factor", factor < 1f)
        assertEquals(1280, (2720 * factor).toInt())
    }

    @Test
    fun `an image inside the edge limit is not scaled`() {
        val policy = DiagStoragePolicy(maxImageEdgePx = 1280)

        assertEquals(1f, policy.scaleFor(800, 600), 0.0001f)
    }

    @Test
    fun `an image over the byte cap is refused`() {
        val policy = DiagStoragePolicy(maxImageBytes = 400_000L)

        assertFalse(policy.acceptsImage(400_001L, imagesSoFar = 0, bytesSoFar = 0L))
        assertTrue(policy.acceptsImage(400_000L, imagesSoFar = 0, bytesSoFar = 0L))
    }

    @Test
    fun `an empty image is refused`() {
        val policy = DiagStoragePolicy()

        assertFalse(policy.acceptsImage(0L, imagesSoFar = 0, bytesSoFar = 0L))
    }

    @Test
    fun `the image count per session is capped`() {
        val policy = DiagStoragePolicy(maxImagesPerSession = 3)

        assertTrue(policy.acceptsImage(1_000L, imagesSoFar = 2, bytesSoFar = 0L))
        assertFalse(policy.acceptsImage(1_000L, imagesSoFar = 3, bytesSoFar = 0L))
    }

    @Test
    fun `the session byte budget is enforced across images`() {
        val policy = DiagStoragePolicy(maxSessionBytes = 5_000L, maxImageBytes = 4_000L)

        assertTrue(policy.acceptsImage(4_000L, imagesSoFar = 0, bytesSoFar = 0L))
        assertFalse(policy.acceptsImage(4_000L, imagesSoFar = 1, bytesSoFar = 4_000L))
    }

    @Test
    fun `only the newest sessions are kept`() {
        val policy = DiagStoragePolicy(maxSessions = 2)

        val keep = policy.sessionsToKeep(listOf("diag-c", "diag-b", "diag-a"))

        assertEquals(listOf("diag-c", "diag-b"), keep)
    }

    @Test
    fun `the default policy is bounded`() {
        val policy = DiagStoragePolicy()

        assertTrue(policy.maxSessions in 1..10)
        assertTrue(policy.maxSessionBytes in 1_000L..100_000_000L)
        assertTrue(policy.maxTotalBytes >= policy.maxSessionBytes)
        assertTrue(policy.maxImagesPerSession in 1..100)
    }
}
