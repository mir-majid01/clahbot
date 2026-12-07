package com.clahbot.gesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import com.clahbot.game.GameState
import com.clahbot.game.ScreenBox
import com.clahbot.game.ScreenObservation
import com.clahbot.service.ClahAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

sealed class GestureResult {
    object Completed : GestureResult()
    object Cancelled : GestureResult()
    object Expired : GestureResult()
    object Blocked : GestureResult()
    data class Failed(val reason: String) : GestureResult()
}

sealed class PreflightResult {
    object Allowed : PreflightResult()
    data class Blocked(val reason: String) : PreflightResult()
    data class Cancel(val reason: String) : PreflightResult()
}

enum class GesturePriority { MANUAL, WALL_UPGRADE, ATTACK_MACRO, TRIGGER, RECOVERY, SHARED }

enum class ScreenOwnership { EXCLUSIVE, SHARED, NONE }

class CancelToken {
    @Volatile
    private var cancelled = false
    fun cancel() { cancelled = true }
    val isCancelled: Boolean get() = cancelled
}

data class GestureCommand(
    val kind: Kind,
    val sessionId: Long,
    val transactionId: Long,
    val wallTxnId: Long? = null,
    val frameHash: String,
    val captureTimestampMillis: Long,
    val expiresAtMillis: Long,
    val priority: GesturePriority,
    val screenOwnership: ScreenOwnership,
    val cancelToken: CancelToken,
    val customDescription: GestureDescription? = null,
    /** Component that requested the gesture, for the GESTURE log line. */
    val owner: String = "unknown",
    /** Why the gesture was requested (e.g. "scan-scroll"), for the GESTURE log. */
    val reason: String = "",
    /**
     * Extra dispatch timeout beyond the kind default. Multi-stroke custom
     * descriptions (macro playback) can legitimately take longer than a
     * plain tap; without this the authority would report a timed-out
     * gesture the system is still executing.
     */
    val extraTimeoutMs: Long = 0L,
) {
    val targetBox: ScreenBox?
        get() = when (kind) {
            is Kind.Tap -> kind.box
            else -> null
        }

    fun isScreenTouching(): Boolean = kind !is Kind.Wait && kind != Kind.CancelAll

    sealed class Kind {
        data class Tap(val box: ScreenBox) : Kind()
        data class Swipe(
            val fromX: Int,
            val fromY: Int,
            val toX: Int,
            val toY: Int,
            val durationMs: Long,
        ) : Kind()
        data class Wait(val durationMs: Long) : Kind()
        object CancelAll : Kind()
        object GlobalBack : Kind()
    }
}

/**
 * Maximum age of a captured screenshot before a command built from it is rejected.
 * Defaults to 2 seconds: a command older than this is too stale to trust.
 */
const val SCREENSHOT_MAX_AGE_MS = 2_000L

/**
 * Maximum time a command may wait in the park loop (gate held / paused) before
 * being rejected. Prevents a command from waiting forever.
 */
const val MAX_PARK_WAIT_MS = 30_000L

class GestureAuthority {

    /** The accessibility service that actually performs the dispatch. Bound when connected. */
    @Volatile
    private var service: AccessibilityService? = null

    /**
     * The Auto Walls "Allow tapping" switch, mirrored into the authority so the
     * rule is enforced at the SINGLE dispatch point instead of at every caller.
     *
     * While it is off (the production default) the only wall-pipeline command
     * that may touch the screen is the read-only list scroll owned by
     * [SCAN_SCROLL_OWNER]. Wall selection, upgrade, confirmation, Gem and
     * Goblin taps are refused right here and logged as a blocked GESTURE line,
     * even if a caller forgot to check the flag.
     *
     * Fail-closed: a fresh authority starts with tapping off.
     */
    @Volatile
    private var allowWallTapping = false

    /**
     * Session id that currently holds a one-shot SCAN NAVIGATION grant.
     *
     * "Allow tapping" off protects wall selection/upgrade/confirm/Gem taps.
     * Opening the Buildings & Heroes panel from the village is neither of
     * those: Run now must be able to tap the Build hammer, and it may do
     * nothing else. That permission is therefore scoped separately from the
     * scan-scroll exception: a distinct session token, a distinct reason and a
     * single tap. It never widens [isScanScroll] and it never authorises a
     * tap inside the wall list.
     */
    @Volatile
    private var scanNavigationSession = 0L

    /**
     * Session id that currently holds a one-shot WALL-ENTRY navigation grant.
     *
     * The Buildings & Heroes menu may expose the walls as a single `Wall`
     * navigation row rather than as `Wall x N` groups. Opening that screen is
     * navigation, not wall selection or upgrade, so it gets its own one-shot
     * token — separate from the Build-hammer grant, from the read-only scroll
     * and from any future selection/confirmation grant. A grant here can only
     * dispatch the exact wall-entry reason; it can never tap a wall row,
     * Upgrade or Confirm.
     */
    @Volatile
    private var wallEntryNavigationSession = 0L

    /**
     * One-shot WALL-ROW SELECTION grant (Round 4.2).
     *
     * Opening the list, scrolling it and reading it are all separate
     * permissions. Selecting the approved wall is a transaction tap: it
     * requires "Allow tapping" AND this fresh token, which is created
     * immediately before the tap and consumed by the dispatch. A scan grant
     * never implies it.
     */
    @Volatile
    private var wallSelectionSession = 0L

    /**
     * One-shot UPGRADE CONFIRMATION grant (Round 4.2). Distinct from the
     * selection grant on purpose: approving a row is not approving a spend.
     * Created immediately before the confirm tap, consumed by the dispatch,
     * and cleared by [cancelAll].
     */
    @Volatile
    private var wallConfirmSession = 0L

    /** Holds exclusive screen ownership while a wall-upgrade transaction runs. */
    @Volatile
    private var exclusiveOwner: Long? = null

    @Volatile
    private var gateHeld = false
    @Volatile
    private var paused = false

    /** The transaction currently being dispatched, if any. */
    @Volatile
    private var inFlight: Long? = null

    /** The wall-upgrade transaction that currently holds exclusive ownership. */
    @Volatile
    private var wallTxnId: Long? = null

    /** Pending commands waiting to be dispatched, keyed by transactionId. */
    private val pending = mutableMapOf<Long, GestureCommand>()

    /** Serializes dispatch: only one screen-touching command at a time. */
    private val mutex = Mutex()

    fun bind(service: AccessibilityService) {
        this.service = service
    }

    fun unbind() {
        service = null
        cancelAll()
    }

    fun setGateHeld(held: Boolean) { gateHeld = held }

    fun setPaused(paused: Boolean) { this.paused = paused }

    /**
     * Mirrors the Auto Walls "Allow tapping" switch into the dispatch gate.
     * `false` (the default) refuses every wall-pipeline tap at the dispatch
     * point and leaves only the read-only list scroll able to touch the screen.
     */
    fun setAllowWallTapping(allowed: Boolean) { allowWallTapping = allowed }

    /** True when the wall pipeline may dispatch a tap. */
    fun wallTappingAllowed(): Boolean = allowWallTapping

    /**
     * True for the read-only wall-list scroll: a swipe owned by
     * [SCAN_SCROLL_OWNER] whose reason starts with `scan-scroll`.
     *
     * This is the one screen-touching command that stays legal while
     * "Allow tapping" is off — it never selects, upgrades or confirms anything.
     */
    fun isScanScroll(command: GestureCommand): Boolean =
        command.kind is GestureCommand.Kind.Swipe &&
            command.owner == SCAN_SCROLL_OWNER &&
            command.reason.startsWith(SCAN_SCROLL_REASON_PREFIX)

    /**
     * Grants one Build-hammer navigation tap to [sessionId]. The scanner calls
     * this immediately before the tap and always releases it in a finally
     * block, so the permission cannot outlive the navigation attempt.
     */
    fun beginScanNavigation(sessionId: Long) {
        scanNavigationSession = sessionId
    }

    /** Releases the navigation grant for [sessionId] (only that session). */
    fun endScanNavigation(sessionId: Long) {
        if (scanNavigationSession == sessionId) scanNavigationSession = 0L
    }

    /**
     * Grants one Wall-entry navigation tap to [sessionId]. The scanner calls
     * this immediately before the tap and always releases it in a finally
     * block, so the permission cannot outlive the navigation attempt.
     */
    fun beginWallEntryNavigation(sessionId: Long) {
        wallEntryNavigationSession = sessionId
    }

    /** Releases the Wall-entry grant for [sessionId] (only that session). */
    fun endWallEntryNavigation(sessionId: Long) {
        if (wallEntryNavigationSession == sessionId) wallEntryNavigationSession = 0L
    }

    /**
     * True for the single Build-hammer tap Run now is allowed to send while
     * tapping is off. It requires the scoped navigation session, the exact
     * reason and the scanner's owner: it is not a general tap exception, it
     * cannot be reused for a second tap, and it does not cover the wall list.
     */
    fun isScanNavigation(command: GestureCommand): Boolean =
        command.kind is GestureCommand.Kind.Tap &&
            command.owner == SCAN_SCROLL_OWNER &&
            command.reason == SCAN_NAVIGATION_REASON &&
            command.sessionId != 0L &&
            command.sessionId == scanNavigationSession

    /**
     * True for the single `Wall` / `Walls` navigation-row tap that opens the
     * wall screen. It is a distinct one-shot grant with its own reason; it
     * cannot be used for a wall group, Upgrade, Confirm or Gem tap.
     */
    fun isWallEntryNavigation(command: GestureCommand): Boolean =
        command.kind is GestureCommand.Kind.Tap &&
            command.owner == SCAN_SCROLL_OWNER &&
            command.reason == WALL_ENTRY_NAVIGATION_REASON &&
            command.sessionId != 0L &&
            command.sessionId == wallEntryNavigationSession

    /**
     * Grants one wall-row selection tap to [sessionId]. The runtime calls this
     * immediately before the tap and releases it in a finally block; a
     * successful dispatch also consumes it inside the authority.
     */
    fun beginWallSelection(sessionId: Long) {
        wallSelectionSession = sessionId
    }

    /** Releases the selection grant for [sessionId] (only that session). */
    fun endWallSelection(sessionId: Long) {
        if (wallSelectionSession == sessionId) wallSelectionSession = 0L
    }

    /**
     * Grants one upgrade-confirmation tap to [sessionId]. Separate from the
     * selection grant: approving the row is not approving the spend.
     */
    fun beginWallConfirm(sessionId: Long) {
        wallConfirmSession = sessionId
    }

    /** Releases the confirmation grant for [sessionId] (only that session). */
    fun endWallConfirm(sessionId: Long) {
        if (wallConfirmSession == sessionId) wallConfirmSession = 0L
    }

    /** True for a wall-row selection tap carrying the fresh selection grant. */
    fun isWallSelection(command: GestureCommand): Boolean =
        command.kind is GestureCommand.Kind.Tap &&
            command.owner == WALL_TXN_OWNER &&
            command.reason == WALL_SELECTION_REASON &&
            command.sessionId != 0L &&
            command.sessionId == wallSelectionSession

    /** True for an upgrade-confirmation tap carrying the fresh confirm grant. */
    fun isWallConfirm(command: GestureCommand): Boolean =
        command.kind is GestureCommand.Kind.Tap &&
            command.owner == WALL_TXN_OWNER &&
            command.reason == WALL_CONFIRM_REASON &&
            command.sessionId != 0L &&
            command.sessionId == wallConfirmSession

    /**
     * Revokes every one-shot wall permission (scan navigation, wall entry,
     * selection, confirmation). A profile change, a manual stop and a service
     * teardown call this so no token can outlive the context that granted it.
     */
    fun revokeWallGrants() {
        scanNavigationSession = 0L
        wallEntryNavigationSession = 0L
        wallSelectionSession = 0L
        wallConfirmSession = 0L
    }

    /**
     * True when the command belongs to the wall pipeline (Auto Walls scan,
     * Auto Walls upgrade, or a recorded wall macro). Internal so the
     * Round 3.5 conflict-repair regression tests can pin the classification.
     */
    internal fun isWallPipeline(command: GestureCommand): Boolean =
        command.owner in WALL_PIPELINE_OWNERS ||
            command.priority == GesturePriority.WALL_UPGRADE

    /** Test/diagnostic view of the current wall transaction session id (null when none). */
    fun wallTxnSessionId(): Long? = wallTxnId

    /** True while any wall transaction holds exclusive screen ownership. */
    fun isOwned(): Boolean = wallTxnId != null

    /**
     * Manual stop: cancel every pending command, release exclusivity.
     * After this returns, no pending command will be dispatched.
     */
    fun cancelAll() {
        // Cancel every pending command's token so in-progress enqueueAndAwait
        // calls observe cancellation and return without dispatching.
        pending.values.forEach { it.cancelToken.cancel() }
        pending.clear()
        exclusiveOwner = null
        wallTxnId = null
        // Navigation and transaction grants die with the run: a cancel, a
        // profile change or a restart must never leave a one-shot tap armed for
        // a later frame.
        revokeWallGrants()
    }

    /**
     * Stops queued wall-pipeline gestures, revokes all one-shot wall grants and
     * releases exclusive wall ownership without cancelling an unrelated macro
     * that may be paused on standby. Any gesture currently in flight with the OS
     * is left to finish safely while future dispatches are blocked immediately.
     */
    fun cancelWallWork(sessionId: Long? = null) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val (_, cmd) = iterator.next()
            if (isWallPipeline(cmd)) {
                cmd.cancelToken.cancel()
                iterator.remove()
            }
        }
        if (sessionId != null) {
            endWallTxn(sessionId)
        } else {
            endWallTxn()
        }
        setAllowWallTapping(false)
        revokeWallGrants()
    }

    /** Cancel a single pending transaction. */
    fun cancelTransaction(transactionId: Long) {
        pending.remove(transactionId)?.cancelToken?.cancel()
    }

    /** True while a gesture is being dispatched. */
    fun isInFlight(): Boolean = inFlight != null

    /** Number of commands currently waiting in the pending queue. */
    fun pendingCount(): Int = pending.size

    /** Call when a wall-upgrade transaction begins. Sets exclusive ownership.
     *  Does not replace an already-active transaction.
     *  @return true if ownership was acquired, false if another transaction is active. */
    fun startWallTxn(sessionId: Long): Boolean {
        if (wallTxnId != null) return false  // a transaction is already active
        wallTxnId = sessionId
        exclusiveOwner = sessionId
        return true
    }

    /** Call when a wall-upgrade transaction ends. Releases ownership.
     *  @return true if ownership was released, false if none was active. */
    fun endWallTxn(): Boolean {
        if (wallTxnId == null) return false
        wallTxnId = null
        exclusiveOwner = null
        return true
    }

    /**
     * Session-scoped release: ends the wall transaction only when it belongs
     * to [sessionId]. Callers that tap with EXCLUSIVE ownership (recovery
     * watchdog, wall upgrader) release with their own session id so a
     * refused or completed gesture never leaves ownership stuck with a
     * session that will never call this again.
     *
     * @return true when the transaction belonged to [sessionId] and was released.
     */
    fun endWallTxn(sessionId: Long): Boolean {
        if (wallTxnId != sessionId) return false
        wallTxnId = null
        exclusiveOwner = null
        return true
    }

    // ==================== preflight ====================

    /**
     * Check a command before dispatch. Runs under the [mutex] so ownership
     * changes are atomic with respect to other commands.
     *
     * Returns:
     *  - [Allowed] if the gesture may proceed;
     *  - [Blocked] if a safety condition forbids it;
     *  - [Cancel] if the command was cancelled or expired.
     */
    suspend fun preflightCheck(
        command: GestureCommand,
        observation: ScreenObservation?
    ): PreflightResult {
        // 1. Cancellation — checked first so a cancelled command never proceeds.
        if (command.cancelToken.isCancelled) {
            return PreflightResult.Cancel("command cancelled")
        }

        // 2. Expiry — command is too old to dispatch.
        val now = System.currentTimeMillis()
        if (now > command.expiresAtMillis) {
            return PreflightResult.Cancel("command expired")
        }

        // 3. Screenshot freshness — reject commands built from old screenshots.
        // Only applies when captureTimestampMillis is > 0 (real screenshot).
        // Attack macros use 0 and skip this check.
        if (command.captureTimestampMillis > 0L) {
            val age = now - command.captureTimestampMillis
            if (age > SCREENSHOT_MAX_AGE_MS) {
                return PreflightResult.Cancel(
                    "screenshot too old: ${age}ms (max ${SCREENSHOT_MAX_AGE_MS}ms)"
                )
            }
        }

        // 4. Frame hash — reject if the screen changed since the command was created.
        // Only applies when frameHash is non-empty.
        if (command.frameHash.isNotEmpty()) {
            val obsHash = observation?.hash ?: ""
            if (obsHash.isNotEmpty() && command.frameHash != obsHash) {
                return PreflightResult.Cancel(
                    "stale frame: screen changed since command was created"
                )
            }
        }

        // 4.5 Allow-Tapping-OFF — enforced at this single dispatch point so a
        // caller that forgets to check cannot slip a tap past the switch.
        // While tapping is off, the ONLY wall-pipeline command allowed to
        // touch the screen is the read-only list scroll. Wall selection,
        // upgrade, confirmation, Gem and Goblin taps are refused here.
        //
        // RECOVERY is exempt (Round 3.5 conflict C3): the watchdog's taps
        // restore the bot's own loop and are not wall upgrades. They remain
        // subject to every other preflight check (scan gate, ownership, gate,
        // screen state, forbidden regions) and release ownership afterwards.
        if (!allowWallTapping && isWallPipeline(command) &&
            !isScanScroll(command) &&
            !isScanNavigation(command) &&
            !isWallEntryNavigation(command) &&
            command.priority != GesturePriority.RECOVERY) {
            return PreflightResult.Blocked(
                "allow tapping is off: only the wall-list scan scroll may touch the screen"
            )
        }

        // 4.6 Wall transaction taps are one-shot and scoped (Round 4.2).
        // Even with "Allow tapping" ON, selecting a row or confirming a spend is
        // only legal when the runtime created the matching fresh grant right
        // before it. Scan, scroll and navigation grants never imply either of
        // them, and the dispatch consumes the grant so it cannot be replayed.
        if (command.owner == WALL_TXN_OWNER &&
            command.kind is GestureCommand.Kind.Tap &&
            (command.reason == WALL_SELECTION_REASON || command.reason == WALL_CONFIRM_REASON) &&
            !isWallSelection(command) &&
            !isWallConfirm(command)
        ) {
            return PreflightResult.Blocked(
                "no fresh one-shot grant for ${command.reason}"
            )
        }

        // 5. Exclusive screen ownership — wall transactions hold ownership continuously.
        if (command.screenOwnership == ScreenOwnership.EXCLUSIVE) {
            // Check if a wall transaction is already active.
            if (wallTxnId != null && wallTxnId != command.sessionId) {
                return PreflightResult.Blocked(
                    "screen owned by wall transaction ${wallTxnId}"
                )
            }
            if (command.sessionId != wallTxnId) {
                // This command claims exclusive ownership for the wall transaction.
                exclusiveOwner = command.sessionId
                wallTxnId = command.sessionId
            }
            // If the session already owns the wall txn, keep ownership.
        } else {
            val owner = exclusiveOwner
            if (owner != null && owner != command.sessionId) {
                return PreflightResult.Blocked(
                    "screen exclusively owned by session $owner"
                )
            }
        }

        // 5.5 Wall-list scan exclusivity — while the read-only scanner owns the
        // screen to scroll the list, no other automation may inject gestures.
        if (ScanGate.isActive() && !ScanGate.ownedBy(command.sessionId)) {
            return PreflightResult.Blocked("wall-list scan owns the screen")
        }

        // 6. Gate / pause.
        if (gateHeld) {
            return PreflightResult.Blocked("gate held by watchdog")
        }
        if (paused) {
            return PreflightResult.Blocked("playback paused")
        }

        // 7. Screen state — only dispatch on a Clash screen.
        if (observation != null) {
            if (observation.state == GameState.NOT_CLASH ||
                observation.state == GameState.UNKNOWN) {
                return PreflightResult.Blocked("not on Clash screen")
            }
        }

        // 8. Forbidden overlap — never tap a never-press box.
        // ATTACK_MACRO strokes are exempt: recorded attack taps legitimately
        // press captions that sit inside forbidden boxes (for example
        // "End Battle"); replaying the user's own recording is explicit
        // intent, and the wall pipeline never uses this priority. Every other
        // priority, including RECOVERY and WALL_UPGRADE, is still checked.
        val target = command.targetBox
        val overlapExempt = command.priority == GesturePriority.ATTACK_MACRO
        if (target != null && !overlapExempt && observation != null) {
            val overlap = observation.forbidden.any { it.intersects(target) }
            if (overlap) {
                return PreflightResult.Blocked("target overlaps a forbidden region")
            }
        }

        return PreflightResult.Allowed
    }

    // ==================== dispatch ====================

    /**
     * Serialize and dispatch one command. Suspends until the command completes,
     * is cancelled, expires, or is blocked by preflight.
     *
     * Only one screen-touching command is in flight at a time. Wait and
     * CancelAll are control commands.
     *
     * [observation] is the current screen classification; required for frame-hash
     * and forbidden-region checks on wall-upgrade commands. Attack macros may
     * pass null since they carry no frame hash.
     */
    suspend fun enqueueAndAwait(
        command: GestureCommand,
        observation: ScreenObservation? = null
    ): GestureResult {
        // Control commands: no screen dispatch.
        if (command.kind is GestureCommand.Kind.Wait) {
            delay(command.kind.durationMs.coerceAtLeast(0L))
            return GestureResult.Completed
        }
        if (command.kind == GestureCommand.Kind.CancelAll) {
            cancelAll()
            return GestureResult.Completed
        }

        // Register as pending so cancelAll() can cancel us.
        pending[command.transactionId] = command

        val startedAt = System.currentTimeMillis()
        val result = mutex.withLock {
            // Remove from pending — we are now the active dispatch.
            pending.remove(command.transactionId)

            // Re-check cancellation under the lock.
            if (command.cancelToken.isCancelled) {
                GestureResult.Cancelled
            } else {
                // Preflight: freshness, hash, ownership, gate, screen state,
                // forbidden overlap. Runs under the mutex for atomicity.
                val preflight = preflightCheck(command, observation)
                when (preflight) {
                    is PreflightResult.Cancel -> {
                        GestureResult.Cancelled
                    }
                    is PreflightResult.Blocked -> {
                        GestureResult.Failed("blocked: ${preflight.reason}")
                    }
                    PreflightResult.Allowed -> {
                        val result = dispatchLocked(command)
                        // A one-shot wall grant is spent by its dispatch, even
                        // when the system refused the gesture: it may never be
                        // replayed against a later frame.
                        consumeWallGrant(command)
                        result
                    }
                }
            }
        }
        // Exactly one GESTURE line per screen-touching command, including the
        // ones preflight refused: a refusal still proves nothing touched the
        // screen, which is what a safety review needs to see.
        GestureTrace.logCommand(
            command = command,
            result = result,
            elapsedMs = System.currentTimeMillis() - startedAt,
            authorityHash = System.identityHashCode(this)
        )
        return result
    }

    private fun consumeWallGrant(command: GestureCommand) {
        if (command.kind !is GestureCommand.Kind.Tap) return
        when (command.reason) {
            WALL_SELECTION_REASON -> endWallSelection(command.sessionId)
            WALL_CONFIRM_REASON -> endWallConfirm(command.sessionId)
        }
    }

    private suspend fun dispatchLocked(command: GestureCommand): GestureResult {
        // Park while gate is held or paused, with a maximum wait so no command
        // waits forever. Check cancellation on every poll.
        val parkDeadline = System.currentTimeMillis() + MAX_PARK_WAIT_MS
        while ((gateHeld || paused) && !command.cancelToken.isCancelled) {
            if (System.currentTimeMillis() > parkDeadline) {
                return GestureResult.Blocked
            }
            delay(50L)
        }
        if (command.cancelToken.isCancelled) return GestureResult.Cancelled

        val now = System.currentTimeMillis()
        if (now > command.expiresAtMillis) return GestureResult.Expired

        val service = service ?: return GestureResult.Failed("accessibility service unavailable")

        // Global BACK is a system action, not a gesture path.
        if (command.kind == GestureCommand.Kind.GlobalBack) {
            return dispatchGlobalBack(service, command)
        }

        val description: GestureDescription
        try {
            description = command.customDescription
                ?: command.kind.toGestureDescription()
        } catch (_: Exception) {
            return GestureResult.Failed("invalid gesture description")
        }

        inFlight = command.transactionId
        try {
            val timeoutMs = (when (command.kind) {
                is GestureCommand.Kind.Swipe ->
                    command.kind.durationMs.coerceAtLeast(1L) + 2_000L
                else -> 2_000L
            }) + command.extraTimeoutMs

            val deferred = CompletableDeferred<String?>()
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    // Only complete if not already cancelled/timed out.
                    if (!command.cancelToken.isCancelled) {
                        deferred.complete(null)
                    }
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (!command.cancelToken.isCancelled) {
                        deferred.complete("accessibility GestureResultCallback.onCancelled")
                    }
                }
            }

            // If already cancelled before dispatch, don't touch the screen.
            if (command.cancelToken.isCancelled) {
                return GestureResult.Cancelled
            }

            val accepted = service.dispatchGesture(description, callback, null)
            if (!accepted) {
                return GestureResult.Failed("accessibility dispatchGesture returned false (service busy or unsupported)")
            }

            val timedOutcome = withTimeoutOrNull(timeoutMs) {
                val failure = deferred.await()
                failure ?: "ok"
            }

            return when (timedOutcome) {
                "ok" -> GestureResult.Completed
                null -> GestureResult.Failed("gesture timed out after ${timeoutMs}ms")
                else -> GestureResult.Failed(timedOutcome)
            }
        } catch (e: CancellationException) {
            return GestureResult.Cancelled
        } catch (e: Exception) {
            return GestureResult.Failed(e.message ?: "dispatch exception")
        } finally {
            inFlight = null
            // Do NOT clear exclusiveOwner/wallTxnId here — wall-upgrade
            // transactions hold ownership continuously across multiple gestures.
            // Clearing is only done via cancelAll() (manual Stop) or
            // endWallTxn() when the transaction truly completes.
        }
    }

    private suspend fun dispatchGlobalBack(
        service: AccessibilityService,
        command: GestureCommand
    ): GestureResult {
        inFlight = command.transactionId
        try {
            // Double-check cancellation before the system call.
            if (command.cancelToken.isCancelled) return GestureResult.Cancelled

            kotlin.runCatching {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }.getOrDefault(false)

            return GestureResult.Completed
        } catch (e: CancellationException) {
            return GestureResult.Cancelled
        } catch (e: Exception) {
            return GestureResult.Failed(e.message ?: "global back exception")
        } finally {
            inFlight = null
            if (exclusiveOwner == command.sessionId) {
                exclusiveOwner = null
            }
        }
    }
    companion object {
        /**
         * The owner name the wall-list scanner uses for every swipe it sends.
         * The dispatch gate recognises exactly this owner plus the
         * `scan-scroll` reason prefix as the one gesture that stays legal
         * while "Allow tapping" is off.
         */
        const val SCAN_SCROLL_OWNER = "AutoWallsDevice"

        /** Reason prefix of the read-only list scroll. */
        const val SCAN_SCROLL_REASON_PREFIX = "scan-scroll"

        /**
         * Exact reason of the one-shot Build-hammer navigation tap. It is
         * deliberately NOT prefixed `scan-scroll`: navigation and list
         * scrolling are different permissions, and neither covers an upgrade.
         */
        const val SCAN_NAVIGATION_REASON = "scan-open-build-menu"

        /**
         * Exact reason of the one-shot `Wall` / `Walls` navigation-row tap that
         * opens the wall screen. It is a third, distinct navigation permission:
         * it cannot be used for the Build hammer, for a list scroll, or for a
         * wall selection / Upgrade / Confirm tap.
         */
        const val WALL_ENTRY_NAVIGATION_REASON = "scan-open-wall-list"

        /** Owner of the wall transaction taps (row selection and confirmation). */
        const val WALL_TXN_OWNER = "AutoWallsRuntime"

        /** Exact reason of the wall-row selection tap (one-shot grant). */
        const val WALL_SELECTION_REASON = "wall-select-row"

        /** Exact reason of the upgrade-confirmation tap (one-shot grant). */
        const val WALL_CONFIRM_REASON = "wall-confirm-upgrade"

        /**
         * Owners that belong to the wall pipeline. A command from one of them
         * is subject to the Allow-Tapping-OFF rule at the dispatch point.
         */
        val WALL_PIPELINE_OWNERS = setOf(
            SCAN_SCROLL_OWNER,
            "AutoWallsRuntime",
            "AutoWallsMachine"
        )

        /**
         * The one process-wide authority.
         *
         * Every automation surface — macro playback, image triggers, the
         * recovery watchdog and the wall scanner — receives THIS instance, so
         * there is exactly one mutex, one exclusive-ownership record and one
         * Allow-Tapping gate for the whole app. [ClahAccessibilityService]
         * binds the live accessibility service to it when it connects.
         */
        @Volatile
        private var sharedInstance: GestureAuthority? = null

        /** The shared authority, created on first use. */
        @JvmStatic
        fun shared(): GestureAuthority =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: GestureAuthority().also { sharedInstance = it }
            }

        /**
         * Replaces the shared instance. Used by tests that need a clean
         * authority; production never calls this.
         */
        @JvmStatic
        fun replaceShared(authority: GestureAuthority?) {
            synchronized(this) { sharedInstance = authority }
        }
    }
}

// ==================== internal helpers ====================

internal fun GestureCommand.Kind.toGestureDescription(): GestureDescription {
    val builder = GestureDescription.Builder()
    val path = Path()
    when (this) {
        is GestureCommand.Kind.Tap -> {
            path.moveTo(box.centerX.toFloat(), box.centerY.toFloat())
            path.lineTo(box.centerX.toFloat(), box.centerY.toFloat())
            builder.addStroke(GestureDescription.StrokeDescription(path, 0L, 40L))
        }
        is GestureCommand.Kind.Swipe -> {
            val dragMs = durationMs.coerceAtLeast(1L)
            path.moveTo(fromX.toFloat(), fromY.toFloat())
            path.lineTo(toX.toFloat(), toY.toFloat())
            // One single-stroke drag with willContinue disabled: adding an un-dispatched
            // continueStroke() to a single GestureDescription fails Android's accessibility validator.
            builder.addStroke(GestureDescription.StrokeDescription(path, 0L, dragMs))
        }
        else -> throw IllegalArgumentException("non-screen-touching kind: $this")
    }
    return builder.build()
}