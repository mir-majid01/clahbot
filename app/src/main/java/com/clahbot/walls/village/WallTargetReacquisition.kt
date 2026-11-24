package com.clahbot.walls.village

import com.clahbot.walls.TargetMode
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallTriggerConfig
import java.util.Locale

/**
 * One FRESH capture used to re-acquire a planned wall row before any future
 * interaction. Nothing here is a scan: it is the frame the caller just read,
 * with the live balances and builder reading that belong to it.
 */
data class ReacquisitionFrame(
    val rows: List<WallCandidate>,
    val captured: Boolean = true,
    val scanId: Long = 0L,
    val villageTag: String? = null,
    /** Live-scan session this fresh frame belongs to, when known. */
    val sessionId: String? = null,
    val gold: Long? = null,
    val elixir: Long? = null,
    val goldStale: Boolean = true,
    val elixirStale: Boolean = true,
    /** Vertical anchor band the planned row occupied on the discovery frame. */
    val plannedAnchorBand: Int? = null,
    /** Vertical anchor band the row occupies on this fresh capture, if known. */
    val freshAnchorBand: Int? = null,
    val freeBuilders: Int? = null,
    /** Whether the user manually confirmed a free regular builder. */
    val buildersConfirmed: Boolean = false,
    /** The Allow Wall Tapping setting. This component never taps regardless. */
    val tappingEnabled: Boolean = false,
)

/**
 * The physical row a follow pass proved on screen, carried into the fresh-frame
 * re-check.
 *
 * [listIndex] and [rowKeys] are POSITIONAL evidence from the discovery frame:
 * they are viewport-local, never a permanent wall id. They are used only to
 * prove the fresh frame still shows the same neighbourhood, which is why a
 * re-ordered list is refused instead of trusted.
 */
data class TargetDescriptor(
    val mode: TargetMode,
    val level: Int,
    val count: Int? = null,
    val price: Long? = null,
    val currency: String? = null,
    val title: String? = null,
    /** Viewport-local position on the discovery frame. */
    val listIndex: Int? = null,
    /** Full row-id signature of the discovery viewport, in list order. */
    val rowKeys: List<String> = emptyList(),
    /** Title band on the discovery frame. */
    val anchorBand: Int? = null,
    val scanId: Long = 0L,
    val sessionId: String = "",
    val villageTag: String,
    val sourceRowId: String? = null,
)

/** Outcome of one dry-run target re-acquisition. */
sealed interface ReacquisitionResult {
    /** True only when every identity, affordability and builder check passed. */
    val checks: List<AuthorizationCheck>

    data class Acquired(
        val candidate: WallCandidate,
        override val checks: List<AuthorizationCheck>,
        /** Always true: this component has no gesture path. */
        val dryRun: Boolean = true,
        /** The row still needs an explicit tap authorization by another layer. */
        val tappingEnabled: Boolean,
        /**
         * True only when the row identity AND affordability AND builder evidence
         * passed. A re-acquired row with a blocker must never be displayed as a
         * ready upgrade.
         */
        val ready: Boolean,
        /** Every failed post-identity check (affordability, builder, reserve). */
        val blockers: List<String>,
        val detail: String,
    ) : ReacquisitionResult

    data class Aborted(
        override val checks: List<AuthorizationCheck>,
        val reason: String,
    ) : ReacquisitionResult
}

/**
 * Re-acquires a followed wall row on a fresh frame (dry run only).
 *
 * A priority level is not a physical wall: several rows can share a level, and
 * the list re-orders after an upgrade. So the target is looked up again by its
 * full identity (level + every known field), never by trusting an old anchor or
 * a previous global list index. The acquisition is refused when:
 *
 *  - the frame was not captured, or belongs to another profile/session/scan;
 *  - no row matches the target, or more than one does (ambiguous);
 *  - the row's known identity changed (price/currency/count);
 *  - the positional evidence from the discovery frame no longer holds: a
 *    different local index or a different row signature means the list
 *    re-ordered;
 *  - the anchor band moved further than [MAX_ANCHOR_SHIFT_BANDS];
 *  - the resource is unknown (a row whose price cannot be attributed to gold or
 *    elixir is never targeted).
 *
 * Affordability and builder evidence do not invalidate the ROW: they are
 * reported as [ReacquisitionResult.Acquired.blockers] and force
 * [ReacquisitionResult.Acquired.ready] to false. An unknown balance is a
 * blocker, never "affordable", and an unconfirmed builder keeps builder
 * authority Unknown.
 *
 * There is no gesture, no device call and no tap in this file. Even an
 * [ReacquisitionResult.Acquired] is only a statement that a future, separately
 * authorized step could target the row; [ReacquisitionResult.Acquired.tappingEnabled]
 * reports the setting but does not act on it.
 */
object WallTargetReacquisition {

    /** Anchor noise tolerance, in [com.clahbot.walls.WallListTraversal.POSITION_BAND_PX] bands. */
    const val MAX_ANCHOR_SHIFT_BANDS = 2

    /**
     * Compatibility entry point for a plan head. A plan's source index is a
     * GLOBAL merged index from the whole scan, so it can only be used when the
     * fresh frame is the same viewport; callers that followed the row should
     * pass the [TargetDescriptor] built from the follow frame instead.
     */
    fun reacquire(
        plan: WallQueuePlan,
        frame: ReacquisitionFrame,
        reserves: WallTriggerConfig = WallTriggerConfig(),
        expectedProfileTag: String? = plan.villageTag,
    ): ReacquisitionResult {
        val head = plan.head
            ?: return ReacquisitionResult.Aborted(emptyList(), "no eligible priority target to re-acquire")
        if (plan.villageTag.isBlank()) {
            return ReacquisitionResult.Aborted(emptyList(), "the plan has no profile identity")
        }
        val target = TargetDescriptor(
            mode = TargetMode.PRIORITY,
            level = head.level,
            count = head.sourceCount,
            price = head.price,
            currency = head.currency,
            listIndex = head.sourceListIndex,
            anchorBand = frame.plannedAnchorBand,
            scanId = plan.scanId,
            sessionId = plan.sessionId,
            villageTag = plan.villageTag,
            sourceRowId = head.sourceCandidateId,
        )
        return reacquire(target, frame, reserves, expectedProfileTag, plan.sessionId)
    }

    fun reacquire(
        target: TargetDescriptor,
        frame: ReacquisitionFrame,
        reserves: WallTriggerConfig = WallTriggerConfig(),
        expectedProfileTag: String? = target.villageTag,
        expectedSessionId: String? = null,
    ): ReacquisitionResult {
        val checks = mutableListOf<AuthorizationCheck>()
        fun check(name: String, passed: Boolean, detail: String) {
            checks += AuthorizationCheck(name, passed, detail)
        }
        fun abort(reason: String): ReacquisitionResult.Aborted =
            ReacquisitionResult.Aborted(checks.toList(), reason)

        check("target level", target.level > 0, "planned level ${target.level}")
        check("plan profile", target.villageTag.isNotBlank(), "plan profile ${target.villageTag}")
        if (target.level <= 0) return abort("the target has no readable level")
        if (target.villageTag.isBlank()) return abort("the target has no profile identity")

        check("fresh frame captured", frame.captured, if (frame.captured) "fresh frame captured" else "no fresh frame")
        if (!frame.captured) return abort("no fresh frame; refusing to target a stale anchor")

        val frameTag = PlayerTags.normalize(frame.villageTag)
        val planTag = PlayerTags.normalize(target.villageTag)
        val expectedTag = PlayerTags.normalize(expectedProfileTag)
        check(
            "profile identity",
            frameTag != null && planTag != null && frameTag == planTag &&
                (expectedTag == null || expectedTag == planTag),
            "fresh frame ${frame.villageTag ?: "unknown"} vs planned ${target.villageTag}",
        )
        if (frameTag == null || planTag == null || frameTag != planTag) {
            return abort("the fresh frame belongs to ${frame.villageTag ?: "an unknown profile"}, not ${target.villageTag}")
        }
        if (expectedTag != null && expectedTag != planTag) {
            return abort("the active profile $expectedTag is not the planned village $planTag")
        }

        val targetSession = target.sessionId.takeIf { it.isNotBlank() }
        val frameSession = frame.sessionId?.takeIf { it.isNotBlank() }
        val expectedSession = expectedSessionId?.takeIf { it.isNotBlank() }
        check(
            "session identity",
            (targetSession == null || frameSession == null || targetSession == frameSession) &&
                (expectedSession == null || targetSession == null || expectedSession == targetSession),
            "fresh session ${frameSession ?: "unknown"} vs target ${targetSession ?: "unknown"}",
        )
        if (targetSession != null && frameSession != null && targetSession != frameSession) {
            return abort("the fresh frame belongs to another live-scan session; re-scan before interacting")
        }
        if (expectedSession != null && targetSession != null && expectedSession != targetSession) {
            return abort("the target was discovered in a superseded scan session; re-scan")
        }

        check(
            "landing frame scan",
            frame.scanId <= 0L || target.scanId <= 0L || frame.scanId >= target.scanId,
            "fresh scan ${frame.scanId} vs planned scan ${target.scanId}",
        )
        if (frame.scanId in 1..target.scanId.coerceAtLeast(1) - 1) {
            return abort("the fresh frame is older than the planned scan")
        }

        // Match by every known piece of row identity, never by index alone.
        val matches = frame.rows.filter { row ->
            row.level == target.level &&
                row.state == WallRowState.IDENTIFIED &&
                (target.price == null || (row.price > 0L && row.price == target.price)) &&
                (target.currency == null || row.currency.equals(target.currency, ignoreCase = true)) &&
                (target.count == null || (row.count != null && row.count == target.count)) &&
                (target.title == null || row.title != null)
        }
        check(
            "row present once",
            matches.size == 1,
            when {
                matches.isEmpty() -> "no row at level ${target.level} matching ${target.count ?: "?"} " +
                    "${target.price ?: "?"} ${target.currency ?: "?"}"
                matches.size > 1 -> "${matches.size} identical rows at level ${target.level}; the target is ambiguous"
                else -> "exactly one matching row at level ${target.level}"
            },
        )
        when {
            matches.isEmpty() -> return abort("the planned row is no longer on screen; re-scan before interacting")
            matches.size > 1 -> return abort("the planned row is ambiguous on the fresh frame; refusing to pick one")
        }
        val row = matches.single()

        if (target.listIndex != null) {
            check(
                "list position unchanged",
                row.listIndex == target.listIndex,
                "row list index ${row.listIndex} vs planned ${target.listIndex}",
            )
            if (row.listIndex != target.listIndex) {
                return abort(
                    "the wall list re-ordered (index ${row.listIndex} vs planned ${target.listIndex}); re-scan"
                )
            }
        } else {
            check("list position unchanged", true, "no positional index to compare")
        }

        if (target.rowKeys.isNotEmpty()) {
            val actualKeys = frame.rows.sortedBy { it.listIndex }.map { it.id }
            check(
                "viewport signature",
                actualKeys == target.rowKeys,
                "fresh viewport signature ${actualKeys.size} row(s) vs discovered ${target.rowKeys.size}",
            )
            if (actualKeys != target.rowKeys) {
                return abort("the rows around the target changed since discovery; the list re-ordered — re-scan")
            }
        }

        val plannedBand = target.anchorBand
        val freshBand = frame.freshAnchorBand
        if (plannedBand != null && freshBand != null) {
            val shift = kotlin.math.abs(freshBand - plannedBand)
            check(
                "anchor stable",
                shift <= MAX_ANCHOR_SHIFT_BANDS,
                "anchor band moved $shift band(s) (maximum $MAX_ANCHOR_SHIFT_BANDS)",
            )
            if (shift > MAX_ANCHOR_SHIFT_BANDS) {
                return abort("the row's anchor moved $shift band(s); the list scrolled since discovery")
            }
        } else {
            check("anchor stable", true, "no anchor band to compare; identity and position were verified instead")
        }

        val currency = row.currency.lowercase(Locale.US)
        check("resource known", currency == "gold" || currency == "elixir", "row currency '$currency'")
        if (currency != "gold" && currency != "elixir") {
            return abort("the row's resource is unknown; it is never assumed affordable or free")
        }
        val blockers = mutableListOf<String>()
        val balance = if (currency == "gold") frame.gold else frame.elixir
        val stale = if (currency == "gold") frame.goldStale else frame.elixirStale
        check(
            "live balance",
            balance != null && !stale,
            when {
                balance == null -> "$currency balance not readable"
                stale -> "$currency balance is stale"
                else -> "$currency balance $balance"
            },
        )
        if (balance == null) {
            blockers += "$currency balance is unknown; affordability is unknown, not affordable"
        } else if (stale) {
            blockers += "$currency balance is stale; affordability is unknown"
        } else {
            val reserve = if (currency == "gold") reserves.goldReserve else reserves.elixirReserve
            val after = balance - row.price
            check(
                "affordable within reserve",
                after >= reserve,
                "$currency $balance - ${row.price} = $after (reserve $reserve)",
            )
            if (after < reserve) {
                blockers += "$currency $balance cannot pay ${row.price} while keeping $reserve"
            }
        }

        val free = frame.freeBuilders
        check(
            "builder confirmed",
            frame.buildersConfirmed && free != null && free > 0,
            when {
                !frame.buildersConfirmed -> "builder availability was not manually confirmed"
                free == null -> "free-builder count is unreadable"
                else -> "$free free builder(s), manually confirmed"
            },
        )
        if (!frame.buildersConfirmed) {
            blockers += "no manually confirmed free regular builder; builder authority stays Unknown"
        } else if (free == null || free <= 0) {
            blockers += "no free regular builder was observed"
        }

        return ReacquisitionResult.Acquired(
            candidate = row,
            checks = checks.toList(),
            tappingEnabled = frame.tappingEnabled,
            ready = blockers.isEmpty(),
            blockers = blockers.toList(),
            detail = buildString {
                append("re-acquired level ${row.level} ")
                append("x${row.count ?: "?"} at ${row.price} $currency ")
                append("(list index ${row.listIndex}, row ${row.id}) — dry run, no tap dispatched")
                if (blockers.isNotEmpty()) append("; not ready: ${blockers.joinToString("; ")}")
            },
        )
    }
}
