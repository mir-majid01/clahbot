package com.clahbot.diag

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method

/**
 * The read-only capture loop.
 *
 * The important guarantees are that exactly three observations are produced,
 * that a failed capture is *recorded* rather than hidden or "fixed" with a
 * gesture, and that nothing in the loop can touch the screen at all.
 */
class DiagCaptureCoordinatorTest {

    private fun success(index: Int) = DiagObservation(
        index = index,
        capturedAtMillis = 1_000L + index,
        success = true,
        foregroundPackage = "com.supercell.clashofclans"
    )

    private fun failure(index: Int, reason: String) = DiagObservation(
        index = index,
        capturedAtMillis = 1_000L + index,
        success = false,
        failureReason = reason
    )

    private class FakeSource(
        private val behaviour: (Int) -> DiagObservation
    ) : DiagObservationSource {
        val requested = mutableListOf<Int>()
        override suspend fun observe(index: Int): DiagObservation {
            requested += index
            return behaviour(index)
        }
    }

    private class RecordingSink : DiagSessionSink {
        var written: DiagSession? = null
        override fun write(session: DiagSession): DiagWriteResult {
            written = session
            return DiagWriteResult(
                directoryPath = "/tmp/${session.id}",
                manifestPath = "/tmp/${session.id}/manifest.json",
                imageCount = 0,
                totalBytes = 0L
            )
        }
    }

    @Test
    fun `exactly three observations are collected when every capture succeeds`() = runBlocking {
        val source = FakeSource { success(it) }
        val sink = RecordingSink()

        val session = DiagCaptureCoordinator(source, sink).run(
            sessionId = "diag-test",
            startedAtMillis = 0L,
            imagesEnabled = false
        )

        assertEquals(3, session.observations.size)
        assertEquals(listOf(1, 2, 3), source.requested)
        assertEquals(listOf(1, 2, 3), session.observations.map { it.index })
        assertEquals(3, session.successfulCaptures)
        assertEquals(0, session.failedCaptures)
        assertNotNull(sink.written)
        assertEquals(3, sink.written!!.observations.size)
    }

    @Test
    fun `the default capture count is three`() {
        assertEquals(3, DiagCaptureCoordinator.DEFAULT_CAPTURE_COUNT)
    }

    @Test
    fun `a failed capture is recorded and the sequence still collects three`() = runBlocking {
        val source = FakeSource { index ->
            if (index == 2) failure(index, "game not in foreground") else success(index)
        }
        val sink = RecordingSink()

        val session = DiagCaptureCoordinator(source, sink).run("diag-test", 0L, false)

        assertEquals(3, session.observations.size)
        assertEquals(2, session.successfulCaptures)
        assertEquals(1, session.failedCaptures)
        assertEquals("game not in foreground", session.observations[1].failureReason)
        // A failed capture is not retried: the source was asked exactly once
        // per index, so a failure can never become a gesture.
        assertEquals(listOf(1, 2, 3), source.requested)
    }

    @Test
    fun `a source exception becomes a recorded failure instead of a crash`() = runBlocking {
        val source = FakeSource { index ->
            if (index == 3) throw IllegalStateException("screenshot unavailable") else success(index)
        }
        val sink = RecordingSink()

        val session = DiagCaptureCoordinator(source, sink).run("diag-test", 0L, false)

        assertEquals(3, session.observations.size)
        val failed = session.observations[2]
        val reason = failed.failureReason
        assertEquals(false, failed.success)
        assertTrue(
            "the failure reason must name the cause, was: $reason",
            reason != null &&
                reason.contains("IllegalStateException") &&
                reason.contains("screenshot unavailable")
        )
    }

    @Test
    fun `the observation source exposes no way to touch the screen`() {
        val methods: Array<Method> = DiagObservationSource::class.java.declaredMethods
        assertEquals(1, methods.size)
        assertEquals("observe", methods[0].name)
        assertEquals(Int::class.java, methods[0].parameterTypes[0])
    }

    @Test
    fun `no diagnostic class declares a gesture, tap, scroll or upgrade method`() {
        val forbidden = listOf("gesture", "dispatch", "tap", "swipe", "scroll", "upgrade", "confirm")
        val classes = listOf(
            DiagCaptureCoordinator::class.java,
            DiagObservationSource::class.java,
            DiagSessionSink::class.java,
            DiagCaptureRunner::class.java,
            AndroidDiagObservationSource::class.java
        )
        for (klass in classes) {
            for (method in klass.declaredMethods) {
                val name = method.name.lowercase()
                for (word in forbidden) {
                    assertTrue(
                        "${klass.simpleName}.${method.name} must not exist: it could touch the screen",
                        !name.contains(word)
                    )
                }
            }
            for (field in klass.declaredFields) {
                val type = field.type.name.lowercase()
                for (word in forbidden) {
                    assertTrue(
                        "${klass.simpleName}.${field.name} has a forbidden type ${field.type.name}",
                        !type.contains(word)
                    )
                }
            }
        }
    }
}
