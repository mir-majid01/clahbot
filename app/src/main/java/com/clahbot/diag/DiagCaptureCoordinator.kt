package com.clahbot.diag

import kotlinx.coroutines.CancellationException

/**
 * The read-only capture loop.
 *
 * It takes exactly [captureCount] observations (three by default) from a
 * source and writes them to a sink. Three rules make it safe:
 *
 *  1. it never dispatches a gesture — the only thing it can do is ask a
 *     [DiagObservationSource] for an observation, and that interface exposes no
 *     gesture, tap or scroll method at all;
 *  2. a failed capture is *recorded*, never hidden and never retried with a
 *     gesture, so a capture failure ends the diagnostic instead of turning into
 *     an attempt to "fix" the screen;
 *  3. it never changes what the production detectors decided — it only records
 *     their answers.
 */
interface DiagObservationSource {
    /**
     * Produces one observation. Implementations must not change the screen.
     * A capture that cannot be trusted must be returned as an observation with
     * `success = false` and a reason.
     */
    suspend fun observe(index: Int): DiagObservation
}

/** Where a finished session is written. */
interface DiagSessionSink {
    fun write(session: DiagSession): DiagWriteResult
}

/** Where a session ended up and what it cost on disk. */
data class DiagWriteResult(
    val directoryPath: String,
    val manifestPath: String,
    val imageCount: Int,
    val totalBytes: Long,
    val skipped: Boolean = false,
    val error: String? = null
)

/**
 * Captures the same screen a fixed number of times, read-only.
 *
 * The three captures are separated by a settle delay so the user can see that
 * the screen is not being touched, and so a repaint between captures does not
 * look like a change of state. The delay is a *wait*, never a gesture.
 */
class DiagCaptureCoordinator(
    private val source: DiagObservationSource,
    private val sink: DiagSessionSink,
    private val captureCount: Int = DEFAULT_CAPTURE_COUNT,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    /**
     * Optional early stop, checked after every observation. The wall-list
     * scroll trace uses it to end its traversal as soon as the production
     * rules have established what they set out to establish, instead of
     * spending the whole capture budget on identical frames.
     */
    private val stopWhen: (DiagObservation) -> Boolean = { false },
    private val wait: suspend (Long) -> Unit = {}
) {

    /**
     * Runs the capture sequence and returns the session that was written.
     *
     * The loop always produces [captureCount] observations: a source that
     * throws is turned into a failed observation so the evidence file always
     * shows exactly what happened at each step.
     */
    suspend fun run(
        sessionId: String,
        startedAtMillis: Long,
        imagesEnabled: Boolean
    ): DiagSession {
        val observations = ArrayList<DiagObservation>(captureCount.coerceAtLeast(0))
        for (index in 1..captureCount) {
            if (settleDelayMs > 0L) wait(settleDelayMs)
            val observation = try {
                source.observe(index)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DiagObservation(
                    index = index,
                    capturedAtMillis = System.currentTimeMillis(),
                    success = false,
                    failureReason = "capture failed: ${e.javaClass.simpleName}" +
                        (e.message?.let { ": $it" } ?: "")
                )
            }
            observations += observation
            if (stopWhen(observation)) break
        }
        val session = DiagSession(
            id = sessionId,
            startedAtMillis = startedAtMillis,
            finishedAtMillis = System.currentTimeMillis(),
            imagesEnabled = imagesEnabled,
            observations = observations
        )
        sink.write(session)
        return session
    }

    companion object {
        /** The brief fixes the capture count at three. */
        const val DEFAULT_CAPTURE_COUNT = 3

        /** Pause between captures so a repaint is not read as a state change. */
        const val DEFAULT_SETTLE_DELAY_MS = 600L
    }
}
