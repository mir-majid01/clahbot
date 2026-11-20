package com.clahbot.diag

import android.content.Context
import com.clahbot.data.AppEventLog
import com.clahbot.game.GameScreenEngine
import com.clahbot.results.AppResultsReader
import com.clahbot.service.ClahAccessibilityService
import com.clahbot.walls.WallDevice
import com.clahbot.walls.WallScrollTraceSource
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What one diagnostic run produced. */
data class DiagRunResult(
    val session: DiagSession?,
    val write: DiagWriteResult?,
    val error: String? = null
) {
    val successfulCaptures: Int get() = session?.successfulCaptures ?: 0
    val failedCaptures: Int get() = session?.failedCaptures ?: 0
}

/**
 * Runs one read-only diagnostic capture.
 *
 * The runner owns the folder, the capture loop and the manifest. It captures
 * the screen three times, records the evidence and writes it to
 * `filesDir/diag/<id>/`. It never dispatches a gesture and never changes a
 * detection decision.
 *
 * The ordinary application log receives two lifecycle lines only ("capture
 * started" / "capture finished"). Every piece of evidence stays inside the
 * diagnostic folder, apart from the app's private storage.
 */
class DiagCaptureRunner(
    private val context: Context,
    private val engine: GameScreenEngine,
    private val reader: AppResultsReader,
    private val policy: DiagStoragePolicy = DiagStoragePolicy(),
    private val imagesEnabled: Boolean = true,
    private val foreground: () -> String? = { ClahAccessibilityService.currentForegroundPackage() }
) {

    /**
     * Captures three frames and writes the evidence.
     *
     * Never throws: a failure is returned as [DiagRunResult.error] so the
     * controller can show the reason instead of crashing the overlay.
     */
    suspend fun run(): DiagRunResult {
        val id = sessionId()
        val store = DiagArtifactStore(context, policy)
        val dir = store.newSessionDir(id)
        var writeResult: DiagWriteResult? = null
        val sink = object : DiagSessionSink {
            override fun write(session: DiagSession): DiagWriteResult =
                store.write(session).also { writeResult = it }
        }
        val source = AndroidDiagObservationSource(
            sessionDir = dir,
            policy = policy,
            engine = engine,
            reader = reader,
            context = context,
            imagesEnabled = imagesEnabled,
            foreground = foreground
        )
        val coordinator = DiagCaptureCoordinator(
            source = source,
            sink = sink,
            captureCount = DiagCaptureCoordinator.DEFAULT_CAPTURE_COUNT,
            settleDelayMs = DiagCaptureCoordinator.DEFAULT_SETTLE_DELAY_MS
        ) { millis -> delay(millis) }

        return try {
            AppEventLog.log("diag: capture started id=$id images=$imagesEnabled")
            val session = coordinator.run(
                sessionId = id,
                startedAtMillis = System.currentTimeMillis(),
                imagesEnabled = imagesEnabled
            )
            AppEventLog.log(
                "diag: capture finished id=$id captures=${session.observations.size} " +
                    "usable=${session.successfulCaptures} failed=${session.failedCaptures}"
            )
            DiagRunResult(session = session, write = writeResult, error = null)
        } catch (e: Throwable) {
            AppEventLog.log("diag: capture failed id=$id reason=${e.javaClass.simpleName}")
            DiagRunResult(session = null, write = writeResult, error = e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Runs one wall-list SCROLL TRACE: a viewport-by-viewport read-only
     * traversal that records, for every step, the measured panel, the swipe the
     * production geometry dispatched, the dispatch result and the movement
     * verdict.
     *
     * The only gesture it dispatches is the scanner's own read-only list swipe
     * through the shared [com.clahbot.gesture.GestureAuthority] (the `WallDevice`
     * seam the production scan uses). It never selects a row, taps an upgrade,
     * confirms a dialog or enables tapping, and it stops as soon as the
     * production bottom rule is satisfied or the panel can no longer be
     * measured.
     */
    suspend fun runTrace(device: WallDevice, maxSteps: Int): DiagRunResult {
        val id = sessionId()
        val store = DiagArtifactStore(context, policy)
        val dir = store.newSessionDir(id)
        var writeResult: DiagWriteResult? = null
        val sink = object : DiagSessionSink {
            override fun write(session: DiagSession): DiagWriteResult =
                store.write(session).also { writeResult = it }
        }
        val capture = AndroidDiagObservationSource(
            sessionDir = dir,
            policy = policy,
            engine = engine,
            reader = reader,
            context = context,
            imagesEnabled = imagesEnabled,
            foreground = foreground
        )
        val source = WallScrollTraceSource(
            capture = capture,
            device = device,
            maxSteps = maxSteps,
            settleMs = WallScrollTraceSource.DEFAULT_SETTLE_MS
        ) { millis -> delay(millis) }
        val coordinator = DiagCaptureCoordinator(
            source = source,
            sink = sink,
            captureCount = maxSteps,
            settleDelayMs = 0L,
            stopWhen = { observation -> observation.scrollStep?.traceComplete == true }
        ) { millis -> delay(millis) }

        return try {
            AppEventLog.log("diag: scroll trace started id=$id steps=$maxSteps")
            val session = coordinator.run(
                sessionId = id,
                startedAtMillis = System.currentTimeMillis(),
                imagesEnabled = imagesEnabled
            )
            AppEventLog.log(
                "diag: scroll trace finished id=$id viewports=${session.observations.size} " +
                    "movement=${session.scrollMovementObserved} " +
                    "reason=${session.scrollTrace.lastOrNull()?.stopReason ?: "still running"}"
            )
            DiagRunResult(session = session, write = writeResult, error = null)
        } catch (e: Throwable) {
            AppEventLog.log("diag: scroll trace failed id=$id reason=${e.javaClass.simpleName}")
            DiagRunResult(session = null, write = writeResult, error = e.message ?: e.javaClass.simpleName)
        }
    }

    /** A sortable, unique folder name: newest session sorts first. */
    private fun sessionId(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "diag-$stamp-${System.currentTimeMillis() % 1000}"
    }
}
