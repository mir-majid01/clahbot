package com.clahbot.execution

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.os.SystemClock
import com.clahbot.data.AppEventLog
import com.clahbot.data.BotState
import com.clahbot.data.ControllerState
import com.clahbot.data.models.GesturePoint
import com.clahbot.data.models.Macro
import com.clahbot.data.models.RecordedGesture
import com.clahbot.results.ResultCaptureGate
import com.clahbot.service.ClahAccessibilityService
import com.clahbot.game.GameInput
import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.gesture.CancelToken
import com.clahbot.gesture.GestureAuthority
import com.clahbot.gesture.GestureCommand
import com.clahbot.gesture.GesturePriority
import com.clahbot.gesture.GestureResult
import com.clahbot.gesture.ScreenOwnership
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Replays a macro through the accessibility service.
 *
 * Only one player owns the gesture pipeline at a time; starting a new macro
 * cancels whatever was running so a stale loop cannot keep injecting touches.
 */
class MacroPlayer(
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val resultGate: ResultCaptureGate? = null,
    private val onGesturePath: ((List<GesturePoint>, Long, Long) -> Unit)? = null,
    /** OCR reader for live frame inspection during wall-macro playback. */
    private val resultsReader: com.clahbot.results.AppResultsReader? = null,
    /** Game screen engine for inspecting live frames during wall-macro playback. */
    private val gameEngine: com.clahbot.game.GameScreenEngine? = null,
    /** Test hook: when set, dispatch() uses this observation instead of
     * capturing a fresh frame via ClahAccessibilityService.captureGameFrame().
     * Set to null (default) for normal operation. */
    internal var testScreenObservation: com.clahbot.game.ScreenObservation? = null,
    /**
     * Test hook (Round 3.5 conflict C7): a pre-built frame + observation pair
     * returned by [freshObservedFrame] instead of capturing a real frame.
     * Lets the wall-macro regression tests prove the display→frame coordinate
     * mapping without a bound accessibility service. Takes precedence over
     * [testScreenObservation]; null by default.
     */
    internal var testObservedFrame: Pair<ClahAccessibilityService.GameFrame?, com.clahbot.game.ScreenObservation>? = null,
    /** Shared gesture authority used for wall-macro dispatch (ownership + preflight). */
    private val gestureAuthority: com.clahbot.gesture.GestureAuthority? = null
) {

    private var job: Job? = null

    @Volatile
    private var paused = false

    @Volatile
    private var stopped = false

    @Volatile
    private var pausedSince: Long = 0L

    @Volatile
    private var pausedAccumMs: Long = 0L

    @Volatile
    private var runStartedAt: Long = 0L

    @Volatile
    private var stopReason: String? = null

    @Volatile
    private var gateHeld = false

    /** Stable session id shared by every gesture of this playback. */
    private val sessionId: Long = System.currentTimeMillis()

    /** Per-gesture transaction counter. */
    private var transactionId: Long = 0L

    fun play(
        macro: Macro,
        scope: CoroutineScope,
        onFinished: (() -> Unit)? = null,
        onLoopBoundary: (suspend () -> Unit)? = null
    ) {
        active?.let { if (it !== this) it.stop() }
        stopInternal()

        val gestures = macro.gestures.sortedBy { it.timestampMs }
        if (gestures.isEmpty()) {
            BotState.setState(ControllerState.ERROR)
            BotState.setStatus("\"${macro.name}\" has no gestures")
            return
        }
        if (ClahAccessibilityService.instance == null) {
            BotState.setState(ControllerState.ERROR)
            BotState.setStatus("Accessibility service not enabled")
            return
        }

        stopped = false
        paused = false
        BotState.setRepeatCountdown(null)
        BotState.setStartCountdown(null)
        active = this
        BotState.setActiveMacro(macro.id, macro.name)
        BotState.setState(ControllerState.PLAYING)
        BotState.setStatus("Starting \"${macro.name}\"")

        val newJob = scope.launch {
            val self = coroutineContext[Job]
            var iteration = 0
            stopReason = null
            val plan = PlaybackSettings.planFor(macro)
            BotState.beginRunAttacks()
            try {
                if (!startingCountdown(plan)) return@launch
                val startedAt = SystemClock.elapsedRealtime()
                runStartedAt = startedAt

                while (isActive && !stopped && iteration < plan.iterations) {
                    if (iteration > 0) {
                        val before = PlaybackStopPolicy.atRunEnd(
                            repeatRuns = plan.iterations,
                            runsCompleted = iteration,
                            attacks = BotState.runAttackCount.value,
                            attackLimit = plan.stopAfterAttacks,
                            runningMs = runningMs(startedAt),
                            minuteLimit = plan.stopAfterMinutes
                        )
                        if (before.stop) {
                            stopReason = before.reason
                            break
                        }
                    }
                    iteration++
                    BotState.setPlaybackElapsed(runningMs(startedAt))
                    AppEventLog.log(
                        "macro iteration=$iteration " +
                            "iterations=${if (plan.infinite) "infinite" else plan.iterations}"
                    )
                    val runLabel =
                        if (plan.infinite) "Loop $iteration" else "Run $iteration/${plan.iterations}"
                    BotState.setPlaybackRunLabel(
                        if (plan.infinite || plan.iterations > 1) runLabel else null
                    )
                    BotState.setStatus(runLabel)

                    var lastTimestamp = 0L
                    var consecutiveDispatchFailures = 0
                    for (gesture in gestures) {
                        if (!isActive || stopped) break
                        if (!pauseIfRequested()) break
                        if (!awaitGateClear()) break
                        if (plan.stopOnBackground && !ensureForeground()) break

                        val gap = MacroTimeline.gapMillis(
                            (gesture.timestampMs - lastTimestamp).coerceAtLeast(0L),
                            macro.speedMultiplier
                        )
                        if (gap > 0) delay(gap)

                        val service = ClahAccessibilityService.instance
                        if (service == null) {
                            BotState.setState(ControllerState.ERROR)
                            BotState.setStatus("Accessibility service disconnected")
                            return@launch
                        }

                        val gateHeld = resultGate?.isHeld() == true
                        if (gateHeld || shouldGateTap(macro, gesture)) {
                            val engaged = resultGate?.awaitClearance() ?: false
                            AppEventLog.log(
                                "gate ${gesture.gestureType} at ${gesture.timestampMs}ms " +
                                    "held=$gateHeld engaged=$engaged " +
                                    "(${resultGate?.snapshot() ?: "-"})"
                            )
                        }

                        val delivered = dispatch(
                            service,
                            gesture,
                            macro.speedMultiplier,
                            isWallMacro = macro.kind == Macro.KIND_WALL
                        )
                        if (delivered) {
                            consecutiveDispatchFailures = 0
                        } else if (!stopped) {
                            // A failed gesture is never silently skipped: every
                            // later gesture assumes this one landed, so replaying
                            // on after repeated failures would tap the wrong
                            // screen. Log each failure and abort the run once
                            // delivery keeps failing (system cancelling or
                            // rejecting gestures).
                            consecutiveDispatchFailures++
                            AppEventLog.log(
                                "gesture ${gesture.gestureType} at ${gesture.timestampMs}ms " +
                                    "dispatch failed (consecutive: $consecutiveDispatchFailures)"
                            )
                            if (consecutiveDispatchFailures >= MAX_CONSECUTIVE_DISPATCH_FAILURES) {
                                BotState.setState(ControllerState.ERROR)
                                BotState.setStatus("Playback stopped: gesture delivery keeps failing")
                                AppEventLog.log(
                                    "playback aborted: $consecutiveDispatchFailures consecutive failed gestures"
                                )
                                return@launch
                            }
                            BotState.setStatus("Gesture cancelled by system")
                        }
                        lastTimestamp = gesture.timestampMs
                    }

                    if (!stopped) {
                        val decision = PlaybackStopPolicy.atRunEnd(
                            repeatRuns = plan.iterations,
                            runsCompleted = iteration,
                            attacks = BotState.runAttackCount.value,
                            attackLimit = plan.stopAfterAttacks,
                            runningMs = runningMs(startedAt),
                            minuteLimit = plan.stopAfterMinutes
                        )
                        if (decision.stop) {
                            stopReason = decision.reason
                            break
                        }
                    }
                    if (iteration < plan.iterations && !stopped) {
                        if (plan.stopOnBackground && !ensureForeground()) break
                        // The gap between runs is where a wall upgrade may run:
                        // the village is back and no gesture stream is active.
                        if (!pauseIfRequested()) break
                        onLoopBoundary?.invoke()
                        if (stopped || !isActive) break
                        waitBetweenRepeats(
                            totalMs = macro.effectiveRepeatDelayMs,
                            infinite = plan.infinite,
                            stopOnBackground = plan.stopOnBackground
                        )
                    }
                }

                if (!stopped) {
                    BotState.clearActiveMacro()
                    BotState.setState(ControllerState.READY)
                    BotState.setStatus(stopReason ?: "Playback complete")
                    AppEventLog.log("playback stop reason=${stopReason ?: "complete"}")
                    onFinished?.invoke()
                }
            } catch (_: CancellationException) {
                // Stopping is a normal exit path.
            } finally {
                gestureAuthority?.endWallTxn()
                AppEventLog.log("macro loop exit iteration=$iteration stopped=$stopped")
                BotState.setPlaybackRunLabel(null)
                BotState.setPlaybackElapsed(0L)
                BotState.setRepeatCountdown(null)
                BotState.setStartCountdown(null)
                if (job === null || job === self) {
                    job = null
                    if (active === this@MacroPlayer) active = null
                }
            }
        }
        job = newJob
    }

    /** Returns false when Stop was pressed during the countdown. */
    private suspend fun startingCountdown(plan: PlaybackPlan): Boolean {
        if (plan.countdownMs <= 0L) return true
        var remaining = plan.countdownMs
        try {
            while (remaining > 0L && !stopped) {
                val seconds = ((remaining + 999L) / 1000L).toInt()
                BotState.setStartCountdown(seconds)
                BotState.setStatus("Starting in ${seconds}s")
                val step = minOf(COUNTDOWN_TICK_MS, remaining)
                delay(step)
                remaining -= step
            }
        } finally {
            BotState.setStartCountdown(null)
        }
        return !stopped
    }

    private fun shouldGateTap(macro: Macro, gesture: RecordedGesture): Boolean =
        resultGate != null &&
            gesture.gestureType == "tap" &&
            gesture.timestampMs >= macro.durationMs - LATE_TAP_WINDOW_MS

    /** Returns false when the run must stop because Clash left the foreground. */
    private suspend fun pauseIfRequested(): Boolean {
        if (!paused) return !stopped
        if (pausedSince <= 0L) pausedSince = SystemClock.elapsedRealtime()
        awaitResume()
        if (!paused && pausedSince > 0L) {
            pausedAccumMs += (SystemClock.elapsedRealtime() - pausedSince).coerceAtLeast(0L)
            pausedSince = 0L
        }
        return !stopped
    }

    private suspend fun ensureForeground(): Boolean {
        if (!ClahAccessibilityService.isGameForeground()) {
            stopReason = "Clash left the foreground"
            stopped = true
            BotState.setStatus(stopReason ?: "Playback stopped")
            BotState.setState(ControllerState.READY)
            AppEventLog.log("playback stop reason=Clash left the foreground")
            return false
        }
        if (!paused) return true
        awaitResume()
        if (!paused && pausedSince > 0L) {
            pausedAccumMs += (SystemClock.elapsedRealtime() - pausedSince).coerceAtLeast(0L)
            pausedSince = 0L
        }
        return !stopped
    }

    private fun runningMs(startedAt: Long): Long {
        val now = SystemClock.elapsedRealtime()
        val pausedNow = if (paused && pausedSince > 0L) now - pausedSince else 0L
        return (now - startedAt - pausedAccumMs - pausedNow).coerceAtLeast(0L)
    }

    /**
     * Waits between repetitions, publishing the remaining whole seconds for the
     * controller. Foreground loss pauses the wait; stopping cancels it.
     */
    private suspend fun waitBetweenRepeats(
        totalMs: Long,
        infinite: Boolean,
        stopOnBackground: Boolean
    ) {
        if (totalMs <= 0L) return
        var remaining = totalMs
        try {
            while (remaining > 0L && !stopped) {
                if (!pauseIfRequested()) break
                if (!awaitGateClear()) break
                if (stopOnBackground && !ensureForeground()) break
                if (totalMs >= COUNTDOWN_MIN_MS) {
                    val seconds = ((remaining + 999L) / 1000L).toInt()
                    BotState.setRepeatCountdown(seconds)
                    BotState.setStatus(
                        "Next " + (if (infinite) "loop" else "run") + " in ${seconds}s"
                    )
                }
                val step = minOf(COUNTDOWN_TICK_MS, remaining)
                delay(step)
                remaining -= step
            }
        } finally {
            BotState.setRepeatCountdown(null)
        }
    }

    private fun pauseReason(): String {
        val front = ClahAccessibilityService.foregroundLabel()
        return if (front.startsWith("com.clahbot")) {
            "Paused — open Clash, then Resume"
        } else {
            "Paused — " + front.take(18)
        }
    }

    private suspend fun awaitResume() {
        while (paused && !stopped) delay(PAUSE_POLL_MS)
    }

    /**
     * Parks the loop while the watchdog reports a taught "wait" screen, and
     * resumes as soon as that screen is gone. It is a separate flag from the
     * user's pause, so gating never undoes a manual pause or vice versa.
     */
    private suspend fun awaitGateClear(): Boolean {
        while (gateHeld && !stopped) delay(PAUSE_POLL_MS)
        return !stopped
    }

    /**
     * Dispatches one recorded gesture.
     *
     * Wall macros are validated against a fresh frame + observation and then
     * dispatched through the shared GestureAuthority (WALL_UPGRADE priority,
     * exclusive ownership, forbidden check in frame space — C7).
     *
     * Attack macros are dispatched through the shared GestureAuthority with
     * the ATTACK_MACRO priority (C4): the ScanGate refusal and the
     * Clash-screen check still apply, the wall-tapping switch and the
     * forbidden-region check do not.
     *
     * [service] is retained for API compatibility with tests; direct
     * accessibility dispatch no longer happens here — every stroke goes
     * through GestureAuthority.
     */
    internal suspend fun dispatch(
        service: ClahAccessibilityService?,
        gesture: RecordedGesture,
        speed: Float,
        isWallMacro: Boolean = false
    ): Boolean {
        val paths = MacroTimeline.playbackPaths(
            gesture,
            speed,
            screenWidth,
            screenHeight
        )
        if (paths.isEmpty()) return false

        // Wall macros: validate against the live screen before every gesture.
        if (isWallMacro) {
            // Start exclusive ownership for this wall transaction. Reject if
            // another transaction already owns the screen.
            val authority = gestureAuthority ?: GestureAuthority.shared()
            if (!authority.startWallTxn(sessionId)) return false

            // Obtain a fresh frame + observation before every wall-macro
            // gesture: the validation and the dispatched gesture must be built
            // from the SAME capture, or they describe different screens.
            val observed = freshObservedFrame() ?: return false
            val (frame, observation) = observed

            // Reject POPUP / UNKNOWN / inappropriate screen states.
            if (observation.state == GameState.POPUP ||
                observation.state == GameState.UNKNOWN) {
                return false
            }

            // Round 3.5 conflict C7 — the recorded path is in screen pixels
            // (MacroTimeline denormalises with the display size) while the
            // observation's forbidden boxes are in captured-frame pixels.
            // Map through GameInput.fromScreen (the inverse of toScreen)
            // instead of re-scaling by screen size, so on windowed captures
            // (API 34+) the compared boxes live in the same space. Without a
            // frame (test observation) the spaces coincide: identity mapping.
            val path = paths.first()
            val mapped = path.points.map { point ->
                if (frame != null) {
                    GameInput.fromScreen(point.x.toInt(), point.y.toInt(), frame)
                } else {
                    Point(point.x.toInt(), point.y.toInt())
                }
            }
            val frameStart = mapped.first()
            val frameEnd = mapped.last()
            // Compare components: android.graphics.Point.equals is not
            // mocked in plain JVM tests.
            val samePoint = frameStart.x == frameEnd.x && frameStart.y == frameEnd.y
            val validationBox = if (samePoint) {
                ScreenBox(frameStart.x, frameStart.y, frameStart.x, frameStart.y)
            } else {
                ScreenBox(
                    left = minOf(frameStart.x, frameEnd.x),
                    top = minOf(frameStart.y, frameEnd.y),
                    right = maxOf(frameStart.x, frameEnd.x),
                    bottom = maxOf(frameStart.y, frameEnd.y)
                )
            }
            if (observation.forbidden.any { it.intersects(validationBox) }) {
                AppEventLog.log(
                    "wall macro: skipped forbidden gesture at ${gesture.timestampMs}ms " +
                        "type=${gesture.gestureType}"
                )
                return false
            }

            // Route wall-macro dispatch through the shared GestureAuthority so
            // ownership and preflight (frame hash, forbidden overlap) are
            // enforced. The dispatched coordinates stay in screen space (the
            // system executes display pixels); only the validation above used
            // frame pixels. Swipes replay as swipes (C7) — previously every
            // wall-macro gesture was built as a tap.
            val isSwipe = gesture.gestureType == "swipe" &&
                (frameStart.x != frameEnd.x || frameStart.y != frameEnd.y)
            transactionId++
            val command = GestureCommand(
                kind = if (isSwipe) {
                    GestureCommand.Kind.Swipe(
                        path.points.first().x.toInt(), path.points.first().y.toInt(),
                        path.points.last().x.toInt(), path.points.last().y.toInt(),
                        path.durationMs.coerceAtLeast(1L)
                    )
                } else {
                    GestureCommand.Kind.Tap(
                        ScreenBox(
                            path.points.first().x.toInt(), path.points.first().y.toInt(),
                            path.points.first().x.toInt(), path.points.first().y.toInt()
                        )
                    )
                },
                sessionId = sessionId,
                transactionId = transactionId,
                frameHash = observation.hash,
                captureTimestampMillis = System.currentTimeMillis(),
                expiresAtMillis = System.currentTimeMillis() + 5_000,
                priority = GesturePriority.WALL_UPGRADE,
                screenOwnership = ScreenOwnership.EXCLUSIVE,
                cancelToken = CancelToken(),
                owner = "MacroPlayer",
                reason = if (isSwipe) "wall-macro-swipe" else "wall-macro-tap"
            )
            val result = authority.enqueueAndAwait(command, observation)
            return result == GestureResult.Completed
        }

        // Non-wall (attack) macros route through the shared GestureAuthority
        // with the ATTACK_MACRO priority (Round 3.5 conflict C4). Preflight
        // still applies the ScanGate refusal (step 5.5, fast-path above) and
        // the Clash-screen check (step 7, via the fresh observation below),
        // but is exempt from the wall-tapping switch and the forbidden-region
        // check: recorded attack taps legitimately press captions that sit
        // inside forbidden boxes (for example "End Battle").
        if (com.clahbot.gesture.ScanGate.isActive()) {
            AppEventLog.log("macro gesture blocked: wall-list scan owns the screen")
            return false
        }
        val description = try {
            val builder = GestureDescription.Builder()
            for (path in paths) {
                builder.addStroke(
                    GestureDescription.StrokeDescription(
                        buildPath(path.points, gesture.gestureType),
                        path.startOffsetMs,
                        path.durationMs.coerceAtLeast(1L)
                    )
                )
            }
            builder.build()
        } catch (_: Exception) {
            return false
        }
        val totalDuration = paths.maxOf { it.startOffsetMs + it.durationMs }
        if (onGesturePath != null) {
            for (path in paths) {
                onGesturePath.invoke(path.points, path.startOffsetMs, path.durationMs)
            }
        }

        // Fresh observation for the Clash-screen check. When capture or OCR
        // cannot produce one the stroke still replays — a failed inspection
        // must not break the attack loop — but step 7 is skipped; the GESTURE
        // trace records that it dispatched without an observation.
        val observation = freshObservedFrame()?.second
        if (observation == null) {
            AppEventLog.log(
                "attack macro dispatched without a fresh observation " +
                    "(screen capture or inspection failed)"
            )
        }
        val strokeStart = paths.first().points.first()
        val strokeEnd = paths.first().points.last()
        val command = GestureCommand(
            kind = GestureCommand.Kind.Tap(
                ScreenBox(
                    strokeStart.x.toInt(), strokeStart.y.toInt(),
                    strokeEnd.x.toInt(), strokeEnd.y.toInt()
                )
            ),
            sessionId = sessionId,
            transactionId = ++transactionId,
            // Attack macros carry no frame evidence: they replay a user
            // recording, not a decision made from the current screenshot.
            frameHash = "",
            captureTimestampMillis = 0L,
            expiresAtMillis = System.currentTimeMillis() + totalDuration +
                DISPATCH_TIMEOUT_SLACK_MS,
            priority = GesturePriority.ATTACK_MACRO,
            screenOwnership = ScreenOwnership.SHARED,
            cancelToken = CancelToken(),
            customDescription = description,
            owner = "MacroPlayer",
            reason = "macro-playback",
            extraTimeoutMs = totalDuration
        )
        val result = (gestureAuthority ?: GestureAuthority.shared())
            .enqueueAndAwait(command, observation)
        return result == GestureResult.Completed
    }

    /**
     * Captures a fresh frame AND its screen observation in one pass, for
     * wall-macro and attack-macro validation. Returning the frame with the
     * observation guarantees the validation and the dispatched gesture are
     * built from the same capture (Round 3.5 conflict C7) — previously the
     * two came from different sources and could disagree about the screen.
     * Returns null when capture, OCR, or inspection fails — never falls back
     * to cached/stale forbidden regions. Uses [testScreenObservation] when
     * set (tests): no frame is captured, so coordinate mapping degrades to
     * identity.
     */
    private suspend fun freshObservedFrame(): Pair<ClahAccessibilityService.GameFrame?, ScreenObservation>? {
        return try {
            testObservedFrame
                ?: testScreenObservation?.let { null to it } ?: run {
                val frame = ClahAccessibilityService.captureGameFrame() ?: return@run null
                val page = runCatching { resultsReader?.page(frame.bitmap) }.getOrNull()
                    ?: return@run null
                val observation = runCatching {
                    gameEngine?.inspect(frame.bitmap, page, null)
                }.getOrNull() ?: return@run null
                frame to observation
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildPath(points: List<GesturePoint>, type: String): Path {
        val path = Path()
        val first = points.first()
        path.moveTo(first.x, first.y)
        if (type != "swipe" || points.size < 2) return path
        for (i in 1 until points.size) {
            path.lineTo(points[i].x, points[i].y)
        }
        return path
    }

    fun pause() {
        if (job == null) return
        if (!paused) pausedSince = SystemClock.elapsedRealtime()
        paused = true
        BotState.setState(ControllerState.PLAYBACK_PAUSED)
        BotState.setStatus("Paused")
    }

    fun resume() {
        if (job == null) return
        if (pausedSince > 0L) {
            pausedAccumMs += (SystemClock.elapsedRealtime() - pausedSince).coerceAtLeast(0L)
            pausedSince = 0L
        }
        paused = false
        BotState.setState(ControllerState.PLAYING)
        BotState.setStatus("Playing")
    }

    fun isPaused(): Boolean = paused

    /** Held true by the watchdog while a taught wait screen is showing. */
    fun setGateHeld(held: Boolean) {
        gateHeld = held
    }

    fun isRunning(): Boolean = job != null

    fun runningElapsedMs(): Long =
        if (job == null || runStartedAt <= 0L) 0L else runningMs(runStartedAt)

    fun stop() {
        stopInternal()
        BotState.clearActiveMacro()
        BotState.setState(ControllerState.STOPPING)
        BotState.setStatus("Playback stopped")
    }

    private fun stopInternal() {
        stopped = true
        paused = false
        gateHeld = false
        BotState.setRepeatCountdown(null)
        BotState.setStartCountdown(null)
        job?.cancel()
        job = null
        if (active === this) active = null
    }

    companion object {
        private const val PAUSE_POLL_MS = 40L
        private const val COUNTDOWN_TICK_MS = 250L
        private const val COUNTDOWN_MIN_MS = 1_000L
        private const val DISPATCH_TIMEOUT_SLACK_MS = 1_500L

        /** Abort a run once this many gestures in a row fail to deliver. */
        private const val MAX_CONSECUTIVE_DISPATCH_FAILURES = 3
        private const val LATE_TAP_WINDOW_MS = 15_000L

        @Volatile
        private var active: MacroPlayer? = null

        fun stopActive() {
            active?.stop()
        }

        fun hasActivePlayer(): Boolean = active != null
    }
}
