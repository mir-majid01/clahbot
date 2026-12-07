package com.clahbot.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotCooldownTest {

    @Test
    fun `unthrottled device pays zero initial screenshot delay`() {
        val cooldown = ScreenshotCooldown()

        cooldown.recordAttempt(1_000L)
        assertEquals(0L, cooldown.pendingDelayMs(1_200L))
    }

    @Test
    fun `interval rejection triggers backoff and enforces minimum spacing on follow-up captures`() {
        val cooldown = ScreenshotCooldown(minIntervalMs = 1_050L, throttleWindowMs = 5_000L)

        cooldown.recordAttempt(10_000L)
        val retryDelay = cooldown.recordIntervalError(10_400L)
        assertEquals(650L, retryDelay)

        // Immediately after interval throttling, pendingDelayMs blocks rapid bursts.
        assertTrue(cooldown.pendingDelayMs(10_450L) >= 500L)
        assertEquals(0L, cooldown.pendingDelayMs(11_100L))

        // After throttleWindowMs elapses cleanly without interval errors, fast mode returns.
        assertEquals(0L, cooldown.pendingDelayMs(16_000L))
    }
}
