package com.clahbot.walls

import java.util.Locale

/**
 * Round 4.3 Stage 5 — the explicit builder state the planner and the approval
 * gate act on.
 *
 * The detector already excludes the Goblin Builder, the Builder's Apprentice,
 * BOB and the laboratory from the *regular* builder count. This model makes the
 * four outcomes the rest of the app cares about explicit and non-overlapping:
 *
 *  - [AVAILABLE] — a live (or still-fresh retained) reading says at least one
 *    regular builder is free;
 *  - [BUSY] — the reading is valid but every regular builder is occupied;
 *  - [UNKNOWN] — the frame did not answer the question (unreadable strip,
 *    unclassified face, low confidence, no evidence);
 *  - [STALE] — a reading exists but is older than the approval window.
 *
 * Only [AVAILABLE] may authorize an upgrade. [UNKNOWN] and [STALE] are
 * fail-closed, exactly like a missing balance. The helper flags are carried for
 * the explanation only; they are never added to the regular count.
 *
 * Pure JVM: no device, no gesture, no Android call.
 */
enum class BuilderReadiness { AVAILABLE, BUSY, UNKNOWN, STALE }

data class BuilderModel(
    val state: BuilderReadiness,
    val free: Int?,
    val busy: Int?,
    val total: Int?,
    /** A Goblin Builder offer was proven; it is excluded from [free]/[total]. */
    val goblinOffer: Boolean,
    val goblinKnown: Boolean,
    /** A Builder's Apprentice was seen; excluded from the regular count. */
    val apprenticeSeen: Boolean,
    /** BOB was seen; excluded from the regular count. */
    val bobSeen: Boolean,
    /** `live`, `retained` or `none`. */
    val evidence: String,
    /** Age of the reading in milliseconds at evaluation time. */
    val ageMs: Long,
    /** Exact, human-readable reason for [state]. */
    val reason: String,
) {
    /** The single fact the approval gate may use. */
    val canUpgrade: Boolean get() = state == BuilderReadiness.AVAILABLE

    /** Helpers that were seen but deliberately not counted as builders. */
    fun helpersExcluded(): List<String> = buildList {
        if (goblinOffer) add("Goblin Builder")
        if (apprenticeSeen) add("Builder's Apprentice")
        if (bobSeen) add("BOB")
    }
}

object BuilderModels {

    /** Same window the approval gate uses for the scan itself. */
    const val MAX_AGE_MS = WallApprovalGate.MAX_SCAN_AGE_MS

    fun from(report: AutoWallsScanReport, nowMillis: Long): BuilderModel {
        val evidence = report.builderEvidence.ifBlank { WallBuilderState.EVIDENCE_NONE }
        val age = nowMillis - report.at
        val base = BuilderModel(
            state = BuilderReadiness.UNKNOWN,
            free = report.builderFree,
            busy = report.builderBusy,
            total = report.builderTotal,
            goblinOffer = report.builderGoblinOffer,
            goblinKnown = report.builderGoblinKnown,
            apprenticeSeen = report.builderApprentice,
            bobSeen = report.builderBob,
            evidence = evidence,
            ageMs = age,
            reason = "builder availability is unknown — scan again",
        )

        if (evidence != WallBuilderState.EVIDENCE_LIVE &&
            evidence != WallBuilderState.EVIDENCE_RETAINED
        ) {
            return base.copy(
                state = BuilderReadiness.UNKNOWN,
                reason = "no live builder reading in the last scan — scan again",
            )
        }
        if (age < 0L || age > MAX_AGE_MS) {
            return base.copy(
                state = BuilderReadiness.STALE,
                reason = when {
                    age < 0L -> "the builder reading has a future timestamp"
                    else -> "the builder reading is ${age / 1000}s old " +
                        "(maximum ${MAX_AGE_MS / 1000}s) — scan again"
                },
            )
        }
        val free = report.builderFree
        val total = report.builderTotal
        if (!report.builderDetected || free == null || total == null) {
            return base.copy(
                state = BuilderReadiness.UNKNOWN,
                reason = "the builder strip did not answer — scan again",
            )
        }
        if (report.builderConfidence < BuilderDetection.MIN_CONFIDENCE_TO_AUTHORIZE) {
            return base.copy(
                state = BuilderReadiness.UNKNOWN,
                reason = "builder confidence " +
                    "${format(report.builderConfidence)} is below " +
                    format(BuilderDetection.MIN_CONFIDENCE_TO_AUTHORIZE) + " — scan again",
            )
        }
        if (free <= 0) {
            return base.copy(
                state = BuilderReadiness.BUSY,
                reason = "no free regular builder ($free/$total free)",
            )
        }
        return base.copy(
            state = BuilderReadiness.AVAILABLE,
            reason = "$free/$total regular builder(s) free" +
                if (evidence == WallBuilderState.EVIDENCE_RETAINED) {
                    " (retained reading)"
                } else {
                    ""
                },
        )
    }

    /** Same rules for a raw detector reading, used by diagnostics and tests. */
    fun from(
        reading: BuilderDetection.Reading,
        evidence: String,
        atMillis: Long,
        nowMillis: Long,
    ): BuilderModel {
        val age = nowMillis - atMillis
        val base = BuilderModel(
            state = BuilderReadiness.UNKNOWN,
            free = reading.freeBuilders,
            busy = reading.busyBuilders,
            total = reading.totalBuilders,
            goblinOffer = reading.goblinBuilderOffer,
            goblinKnown = reading.goblinOfferKnown,
            apprenticeSeen = reading.builderApprenticeHelper,
            bobSeen = reading.bOBDetected,
            evidence = evidence,
            ageMs = age,
            reason = "builder availability is unknown — scan again",
        )
        if (evidence != WallBuilderState.EVIDENCE_LIVE &&
            evidence != WallBuilderState.EVIDENCE_RETAINED
        ) {
            return base.copy(reason = "no live builder reading — scan again")
        }
        if (age < 0L || age > MAX_AGE_MS) {
            return base.copy(
                state = BuilderReadiness.STALE,
                reason = "the builder reading is ${age / 1000}s old — scan again",
            )
        }
        val free = reading.freeBuilders
        val total = reading.totalBuilders
        if (reading.status == BuilderDetection.Status.UNCERTAIN ||
            free == null || total == null
        ) {
            return base.copy(reason = "the builder strip did not answer — scan again")
        }
        if (reading.confidence < BuilderDetection.MIN_CONFIDENCE_TO_AUTHORIZE) {
            return base.copy(reason = "builder confidence is too low — scan again")
        }
        if (free <= 0) {
            return base.copy(
                state = BuilderReadiness.BUSY,
                reason = "no free regular builder ($free/$total free)",
            )
        }
        return base.copy(
            state = BuilderReadiness.AVAILABLE,
            reason = "$free/$total regular builder(s) free",
        )
    }

    private fun format(value: Float): String = String.format(Locale.US, "%.2f", value)
}
