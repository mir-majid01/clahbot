package com.clahbot.walls

/**
 * Round 4.4 Stage 3: the explicit phases of the one-wall approval flow.
 *
 * The old UI had no vocabulary for "a scan finished", "waiting for the user"
 * and "the row was selected but the game dialog is not up yet". Every refusal
 * therefore had to borrow a generic "a scan or an upgrade is already running"
 * message, which stayed on screen even when nothing was running.
 *
 * These phases are the vocabulary. They are explicit about WHO is waiting:
 *  - [SCANNING] / [TARGET_REACQUISITION] — the bot is reading the list;
 *  - [READY_FOR_APPROVAL] — a scan produced a row the user may approve;
 *  - [AWAITING_USER_APPROVAL] — the confirmation dialog is on screen;
 *  - [WALL_SELECTION] — the approved row is being selected;
 *  - [AWAITING_GAME_CONFIRMATION] — the game's own confirmation is expected;
 *  - [VERIFYING_UPGRADE] — the result is being re-read;
 *  - [COMPLETED] / [BLOCKED] / [CANCELLED] / [FAILED] — the run is over and
 *    nothing is locked: a new scan or approval may start immediately.
 */
enum class WallApprovalPhase {
    IDLE,
    SCANNING,
    SCAN_COMPLETE,
    TARGET_REACQUISITION,
    READY_FOR_APPROVAL,
    AWAITING_USER_APPROVAL,
    WALL_SELECTION,
    AWAITING_GAME_CONFIRMATION,
    VERIFYING_UPGRADE,
    COMPLETED,
    BLOCKED,
    CANCELLED,
    FAILED;

    /** The run is over: no lock, and a new scan may start. */
    val isTerminal: Boolean
        get() = this == COMPLETED || this == BLOCKED || this == CANCELLED || this == FAILED

    /** The bot is working; the user may not start a second run. */
    val isBusy: Boolean
        get() = this == SCANNING || this == TARGET_REACQUISITION ||
            this == WALL_SELECTION || this == AWAITING_GAME_CONFIRMATION ||
            this == VERIFYING_UPGRADE

    /** True while the user still has to answer. */
    val awaitsUser: Boolean get() = this == AWAITING_USER_APPROVAL

    /** Short, human name of the phase for the controller. */
    val label: String
        get() = when (this) {
            IDLE -> "Idle"
            SCANNING -> "Scanning the wall list"
            SCAN_COMPLETE -> "Scan complete"
            TARGET_REACQUISITION -> "Re-acquiring the approved wall"
            READY_FOR_APPROVAL -> "Ready for approval"
            AWAITING_USER_APPROVAL -> "Waiting for your approval"
            WALL_SELECTION -> "Selecting the approved wall"
            AWAITING_GAME_CONFIRMATION -> "Waiting for the game's confirmation"
            VERIFYING_UPGRADE -> "Verifying the upgrade"
            COMPLETED -> "Completed"
            BLOCKED -> "Blocked"
            CANCELLED -> "Cancelled"
            FAILED -> "Failed"
        }
}

/**
 * The session-scoped approval state machine (Round 4.4 Stage 3).
 *
 * Rules it enforces:
 *  - every callback names the session it belongs to; a callback from an older
 *    session is ignored and can never move the current run;
 *  - an approval is granted once: a second tap on "Approve one wall" is
 *    ignored, and the grant is bound to the exact approved row;
 *  - a terminal phase (completed / blocked / cancelled / failed) never locks
 *    the flow: a new scan or a new approval may start immediately;
 *  - the phase always names the real reason for a refusal.
 *
 * Pure JVM: no device, no gesture, no Android call.
 */
class WallApprovalFlow {

    sealed interface Result {
        /** The transition was applied. */
        data class Accepted(val phase: WallApprovalPhase) : Result

        /** The transition was refused; [reason] says why. */
        data class Ignored(val reason: String) : Result
    }

    var phase: WallApprovalPhase = WallApprovalPhase.IDLE
        private set

    /** The session every callback must name. 0 means "no session". */
    var sessionId: Long = 0L
        private set

    /** The exact reason for the last transition (or the current refusal). */
    var reason: String = ""
        private set

    /** The row this session may approve. */
    var candidate: WallCandidate? = null
        private set

    /** True while the bot is working on this session. */
    val isBusy: Boolean get() = phase.isBusy

    /** True when the user may press "Approve one wall" right now. */
    val canApprove: Boolean
        get() = phase == WallApprovalPhase.READY_FOR_APPROVAL && candidate != null

    /** Starts a new scan in a NEW session; any older session dies here. */
    @Synchronized
    fun startScan(session: Long): Result {
        if (phase.isBusy) {
            return Result.Ignored("a scan or an upgrade is already running")
        }
        sessionId = session
        candidate = null
        reason = ""
        phase = WallApprovalPhase.SCANNING
        return Result.Accepted(phase)
    }

    /** The scan finished. [selected] is the row it would approve, if any. */
    @Synchronized
    fun scanCompleted(session: Long, selected: WallCandidate?): Result {
        stale(session)?.let { return it }
        if (phase != WallApprovalPhase.SCANNING) {
            return Result.Ignored("no scan is running (phase $phase)")
        }
        phase = WallApprovalPhase.SCAN_COMPLETE
        candidate = selected
        reason = selected?.let { "scan complete: ${it.id}" } ?: "scan complete: no eligible row"
        return Result.Accepted(phase)
    }

    /**
     * Offers one row for approval.
     *
     * Refused while the bot is working or while an approval is already waiting
     * for the user: a second tap must not open a second dialog.
     */
    @Synchronized
    fun prepareApproval(candidate: WallCandidate): Result {
        if (phase.isBusy) {
            return Result.Ignored("a scan or an upgrade is already running")
        }
        if (phase == WallApprovalPhase.AWAITING_USER_APPROVAL) {
            return Result.Ignored("an approval is already waiting for you")
        }
        this.candidate = candidate
        phase = WallApprovalPhase.READY_FOR_APPROVAL
        reason = "ready for approval: ${candidate.id}"
        return Result.Accepted(phase)
    }

    /** The confirmation dialog was shown; the user is being asked. */
    @Synchronized
    fun requestApproval(session: Long): Result {
        stale(session)?.let { return it }
        if (phase != WallApprovalPhase.READY_FOR_APPROVAL) {
            return Result.Ignored("nothing is waiting for approval (phase $phase)")
        }
        phase = WallApprovalPhase.AWAITING_USER_APPROVAL
        reason = "waiting for the user to approve one wall"
        return Result.Accepted(phase)
    }

    /**
     * The user approved ONE wall. The grant is bound to the exact row that
     * was offered; a second tap is ignored instead of starting a second run.
     *
     * The run continues in [runSession], so any late callback of the session
     * the approval came from is stale and cannot touch the running upgrade.
     */
    @Synchronized
    fun grantApproval(
        session: Long,
        approved: WallCandidate,
        runSession: Long = session
    ): Result {
        stale(session)?.let { return it }
        if (phase != WallApprovalPhase.AWAITING_USER_APPROVAL) {
            return Result.Ignored("no approval is pending (phase $phase)")
        }
        val offered = candidate
        if (offered == null || !WallApprovalGate.sameApprovedWall(offered, approved)) {
            // Round 4.4 Stage 4: the refusal names the identity field that
            // differs, so the user sees why the tap was ignored.
            val detail = offered?.let {
                WallApprovalGate.identityDifference(offered, approved)
            }
            return Result.Ignored(
                "the approved row is not the row that was offered" +
                    (detail?.let { ": $it" } ?: "")
            )
        }
        if (runSession != session) sessionId = runSession
        phase = WallApprovalPhase.WALL_SELECTION
        reason = "approved ${approved.id}"
        return Result.Accepted(phase)
    }

    /** Reports a phase the runtime reached (row selected, dialog, verify). */
    @Synchronized
    fun runtimePhase(session: Long, next: WallApprovalPhase): Result {
        stale(session)?.let { return it }
        if (phase.isTerminal) {
            return Result.Ignored("the run already ended (phase $phase)")
        }
        if (!next.isBusy) return Result.Ignored("not a runtime phase: $next")
        phase = next
        return Result.Accepted(phase)
    }

    @Synchronized
    fun complete(session: Long, reason: String): Result = finish(
        session, WallApprovalPhase.COMPLETED, reason
    )

    @Synchronized
    fun block(session: Long, reason: String): Result = finish(
        session, WallApprovalPhase.BLOCKED, reason
    )

    @Synchronized
    fun cancel(session: Long, reason: String): Result = finish(
        session, WallApprovalPhase.CANCELLED, reason
    )

    @Synchronized
    fun fail(session: Long, reason: String): Result = finish(
        session, WallApprovalPhase.FAILED, reason
    )

    /** Clears the flow back to idle (a new profile, a cleared history, ...). */
    @Synchronized
    fun reset(): Result {
        sessionId = 0L
        candidate = null
        reason = ""
        phase = WallApprovalPhase.IDLE
        return Result.Accepted(phase)
    }

    private fun finish(session: Long, next: WallApprovalPhase, reason: String): Result {
        stale(session)?.let { return it }
        phase = next
        this.reason = reason
        return Result.Accepted(phase)
    }

    private fun stale(session: Long): Result.Ignored? =
        if (session != sessionId) {
            Result.Ignored("stale callback for session $session (current session is $sessionId)")
        } else {
            null
        }
}
