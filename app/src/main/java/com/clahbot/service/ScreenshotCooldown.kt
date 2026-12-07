package com.clahbot.service

import android.accessibilityservice.AccessibilityService

/**
 * Adaptive rate-limit cooldown tracker for Android's accessibility screenshot
 * APIs (`takeScreenshot` / `takeScreenshotOfWindow`).
 *
 * Android 11–14 devices reject rapid back-to-back captures within ~1000 ms using
 * [AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT] (`errorCode = 3`).
 * Before an interval error is observed, callers pay zero forced sleep; once
 * throttling is detected on the device, subsequent calls space themselves past
 * the OS cooldown and back off cleanly instead of burning retries in 0 ms.
 */
class ScreenshotCooldown(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val throttleWindowMs: Long = DEFAULT_THROTTLE_WINDOW_MS,
) {
    private val lock = Any()
    private var lastCaptureAtMs: Long = 0L
    private var throttleDetectedAtMs: Long = 0L

    /** Delay in milliseconds to wait before starting a new system capture. */
    fun pendingDelayMs(nowMs: Long): Long = synchronized(lock) {
        if (throttleDetectedAtMs <= 0L) return 0L
        if (nowMs - throttleDetectedAtMs > throttleWindowMs) {
            throttleDetectedAtMs = 0L
            return 0L
        }
        val elapsed = nowMs - lastCaptureAtMs
        if (elapsed < 0L) return 0L
        return (minIntervalMs - elapsed).coerceAtLeast(0L)
    }

    /** Records an attempted or successful capture timestamp for spacing calculations. */
    fun recordAttempt(nowMs: Long) = synchronized(lock) {
        if (nowMs > lastCaptureAtMs) {
            lastCaptureAtMs = nowMs
        }
    }

    /**
     * Records an OS `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` rejection and
     * returns the backoff delay (in ms) to wait before retrying.
     */
    fun recordIntervalError(nowMs: Long): Long = synchronized(lock) {
        throttleDetectedAtMs = nowMs
        val elapsedSinceLast = if (lastCaptureAtMs in 1..nowMs) nowMs - lastCaptureAtMs else 0L
        val remaining = (minIntervalMs - elapsedSinceLast).coerceIn(MIN_RETRY_DELAY_MS, minIntervalMs)
        remaining
    }

    fun reset() = synchronized(lock) {
        lastCaptureAtMs = 0L
        throttleDetectedAtMs = 0L
    }

    companion object {
        const val ERROR_INTERVAL_SHORT = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        const val DEFAULT_MIN_INTERVAL_MS = 1_050L
        const val DEFAULT_THROTTLE_WINDOW_MS = 60_000L
        const val MIN_RETRY_DELAY_MS = 450L
        const val MAX_RETRY_ATTEMPTS = 2
    }
}
