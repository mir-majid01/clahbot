package com.clahbot.walls.village

/**
 * Account identity verification for Auto Walls sessions.
 *
 * Round 4.2: the tag check is an OPTIONAL DIAGNOSTIC, not a session gate.
 *
 * - An explicit active-profile selection is still required before Auto Walls
 *   work; that selection is the internal profile identity (the stored tag).
 * - The user may optionally check the in-game player tag (OCR). The check is
 *   read-only, independent from the wall scanner, and never runs gestures.
 * - A failed or mismatched check is reported on the profile card as the "last
 *   tag check" and is never allowed to block a session.
 * - Multiple distinct readable tags are reported as ambiguous, for display.
 * - The session never silently switches profiles: changing the active tag
 *   resets the tag-check record.
 *
 * This file is pure state + decisions; the OCR reading itself lives in the
 * device layer and feeds [PlayerTagRead] inputs in.
 */
data class ProfileVerification(
    val activeTag: String?,
    val state: State = State.NONE,
    /** Tag as read by OCR (normalized), when a read produced one. */
    val observedTag: String? = null,
    /** True after the device attempted a tag read for this active profile. */
    val readAttempted: Boolean = false,
    /** Human-readable explanation for the current state. */
    val detail: String = "",
) {
    enum class State {
        /** No verification attempted yet for the active profile. */
        NONE,
        /** OCR read the tag and it matched the active profile. */
        VERIFIED_OCR,
        /** OCR could not read the tag; the user manually confirmed the account. */
        VERIFIED_MANUAL,
        /** OCR read a tag that does not match the active profile. */
        MISMATCH,
        /** OCR found multiple distinct tags; the account is not identifiable. */
        AMBIGUOUS,
    }

    /**
     * True when the last tag check matched (or was manually confirmed).
     *
     * Round 4.2: this is display telemetry only. It describes the optional
     * player-tag check; it no longer authorizes or blocks an Auto Walls
     * session. The internal profile identity does that.
     */
    val authorizesSession: Boolean
        get() = when (state) {
            State.VERIFIED_OCR ->
                activeTag != null && observedTag != null && PlayerTags.sameTag(activeTag, observedTag)
            State.VERIFIED_MANUAL -> activeTag != null
            else -> false
        }

    val label: String
        get() = when (state) {
            // Round 4.2: these describe the optional player-tag check only.
            State.NONE -> "not checked (optional)"
            State.VERIFIED_OCR -> "verified (tag match)"
            State.VERIFIED_MANUAL -> "unverified (manually confirmed)"
            State.MISMATCH -> "tag mismatch (check only)"
            State.AMBIGUOUS -> "ambiguous player tag"
        }

    companion object {
        /** A fresh verification record for an explicitly selected profile. */
        fun forProfile(tag: String): ProfileVerification =
            ProfileVerification(
                activeTag = PlayerTags.normalize(tag),
                state = State.NONE,
                detail = "profile selected; tag check is optional",
            )
    }
}

/** Input from the device layer: one OCR attempt at reading the profile tag. */
data class PlayerTagRead(
    /** Raw OCR text found in the tag region (may be empty/noisy). */
    val rawText: String,
    /** True when the reader is confident text in that region was a tag at all. */
    val tagShaped: Boolean,
    /**
     * Typed OCR result. [READABLE] contains exactly one distinct tag,
     * [UNREADABLE] contains no tag, and [AMBIGUOUS] contains multiple
     * distinct tags. The default preserves the legacy two-field calls while
     * making ambiguity a first-class, non-manually-confirmable outcome.
     */
    val outcome: Outcome = if (tagShaped) Outcome.READABLE else Outcome.UNREADABLE,
) {
    enum class Outcome {
        READABLE,
        UNREADABLE,
        AMBIGUOUS,
    }
}

/**
 * Pure transition function: applies a [PlayerTagRead] to the current
 * verification. Never mutates `activeTag` — a wrong-account read becomes a
 * mismatch, never a silent re-target.
 */
fun applyTagRead(
    current: ProfileVerification,
    read: PlayerTagRead,
    nowDetail: String = "",
): ProfileVerification {
    val observed = PlayerTags.normalize(read.rawText)
    return when {
        read.outcome == PlayerTagRead.Outcome.AMBIGUOUS -> {
            if (current.state == ProfileVerification.State.MISMATCH) {
                // A known wrong-account read remains the strongest evidence.
                current.copy(
                    state = ProfileVerification.State.MISMATCH,
                    observedTag = current.observedTag,
                    readAttempted = true,
                    detail = "multiple player tags were readable; the previous mismatch is still the last result" +
                        if (nowDetail.isBlank()) "" else " — $nowDetail",
                )
            } else current.copy(
                state = ProfileVerification.State.AMBIGUOUS,
                observedTag = null,
                readAttempted = true,
                detail = "multiple distinct player tags were readable; the account is ambiguous" +
                    if (nowDetail.isBlank()) "" else " — $nowDetail",
            )
        }
        !read.tagShaped || read.outcome == PlayerTagRead.Outcome.UNREADABLE || observed == null -> {
            when (current.state) {
                ProfileVerification.State.MISMATCH -> current.copy(
                    state = ProfileVerification.State.MISMATCH,
                    observedTag = current.observedTag,
                    readAttempted = true,
                    detail = "player tag not readable on the profile screen; the previous mismatch is still the last result" +
                        if (nowDetail.isBlank()) "" else " — $nowDetail",
                )
                ProfileVerification.State.AMBIGUOUS -> current.copy(
                    state = ProfileVerification.State.AMBIGUOUS,
                    observedTag = null,
                    readAttempted = true,
                    detail = "player tag not readable on the profile screen; the previous ambiguous read is still the last result" +
                        if (nowDetail.isBlank()) "" else " — $nowDetail",
                )
                else -> current.copy(
                    state = ProfileVerification.State.NONE,
                    observedTag = null,
                    readAttempted = true,
                    detail = "player tag not readable on the profile screen${if (nowDetail.isBlank()) "" else " — $nowDetail"}",
                )
            }
        }
        current.activeTag == null -> current.copy(
            state = ProfileVerification.State.NONE,
            observedTag = null,
            readAttempted = true,
            detail = "no active profile selected",
        )
        observed == current.activeTag -> current.copy(
            state = ProfileVerification.State.VERIFIED_OCR,
            observedTag = observed,
            readAttempted = true,
            detail = "on-screen tag matches the selected profile",
        )
        else -> current.copy(
            state = ProfileVerification.State.MISMATCH,
            observedTag = observed,
            readAttempted = true,
            detail = "on-screen tag $observed does not match selected profile ${current.activeTag}",
        )
    }
}

/**
 * Pure transition: the user explicitly confirms the account after an
 * unreadable read. Refused while a readable tag said MISMATCH — a mismatch
 * must be resolved by re-selection or a matching read, never confirmed away.
 */
fun applyManualConfirm(current: ProfileVerification): ProfileVerification {
    require(current.activeTag != null) { "manual confirmation requires an active profile" }
    check(current.readAttempted) {
        "manual confirmation requires an attempted player-tag read"
    }
    check(current.state != ProfileVerification.State.MISMATCH) {
        "a mismatched tag cannot be manually confirmed; re-select the profile first"
    }
    check(current.state != ProfileVerification.State.AMBIGUOUS) {
        "an ambiguous player tag cannot be manually confirmed; resolve the screen and read it again"
    }
    return current.copy(
        state = ProfileVerification.State.VERIFIED_MANUAL,
        detail = "account manually confirmed; tag not machine-read",
    )
}

/**
 * Session gate used by Auto Walls entry points (Round 4.2).
 *
 * Only the explicit selection of an imported profile is required. The internal
 * profile identity — the normalized tag stored with the imported profile — is
 * what the planner and the upgrade authorization use. Player-tag OCR is an
 * optional diagnostic ([ProfileVerification] remains the "last tag check" for
 * the card) and must never block a session: a failed or mismatched read says
 * nothing about which imported profile the user chose.
 *
 * Returns a refusal reason, or null when the session may proceed.
 */
fun profileRefusalReason(activeTag: String?): String? =
    if (activeTag.isNullOrBlank()) {
        "select an imported village profile before starting Auto Walls"
    } else {
        null
    }
