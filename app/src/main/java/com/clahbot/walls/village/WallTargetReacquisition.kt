package com.clahbot.walls.village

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
    val gold: Long? = null,
    val elixir: Long? = null,
    val goldStale: Boolean = true,
    val elixirStale: Boolean = true,
    /** Vertical anchor band the planned row occupied on the scan, if known. */
    val plannedAnchorBand: Int? = null,
    /** Vertical anchor band the row occupies on this fresh capture, if known. */
    val freshAnchorBand: Int? = null,
    val freeBuilders: Int? = null,
    /** Whether the user manually confirmed a free regular builder. */
    val buildersConfirmed: Boolean = false,
    /** The Allow Wall Tapping setting. This component never taps regardless. */
    val tappingEnabled: Boolean = false,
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
 * Re-acquires the priority queue's head row on a fresh frame (dry run only).
 *
 * A priority level is not a physical wall: several rows can share a level, and
 * the list re-orders after an upgrade. So the planned identity is looked up
 * again by full identity (level + price + currency + wall count + title), never
 * by trusting the old anchor or list index alone. The acquisition is refused
 * when:
 *
 *  - the frame was not captured, or belongs to another profile/scan;
 *  - the row is absent, appears more than once (ambiguous), or its identity
 *    changed (level, price, currency, count, title);
 *  - the list re-ordered so the row no longer sits at its planned index;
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

    /** Anchor noise tolerance, in [WallListTraversal.POSITION_BAND_PX] bands. */
    const val MAX_ANCHOR_SHIFT_BANDS = 2

    fun reacquire(
        plan: WallQueuePlan,
        frame: ReacquisitionFrame,
        reserves: WallTriggerConfig = WallTriggerConfig(),
        expectedProfileTag: String? = plan.villageTag,
    ): ReacquisitionResult {
        val checks = mutableListOf<AuthorizationCheck>()
        fun check(name: String, passed: Boolean, detail: String) {
            checks += AuthorizationCheck(name, passed, detail)
        }
        fun abort(reason: String): ReacquisitionResult.Aborted =
            ReacquisitionResult.Aborted(checks.toList(), reason)

        val head = plan.head
        check("queue head", head != null, head?.let { "planned level ${it.level}" } ?: "the queue has no eligible head")
        check("plan profile", plan.villageTag.isNotBlank(), "plan profile ${plan.villageTag}")
        if (head == null) return abort("no eligible priority target to re-acquire")
        if (plan.villageTag.isBlank()) return abort("the plan has no profile identity")

        check("fresh frame captured", frame.captured, if (frame.captured) "fresh frame captured" else "no fresh frame")
        if (!frame.captured) return abort("no fresh frame; refusing to target a stale anchor")

        val frameTag = PlayerTags.normalize(frame.villageTag)
        val planTag = PlayerTags.normalize(plan.villageTag)
        val expectedTag = PlayerTags.normalize(expectedProfileTag)
        check(
            "profile identity",
            frameTag != null && planTag != null && frameTag == planTag &&
                (expectedTag == null || expectedTag == planTag),
            "fresh frame ${frame.villageTag ?: "unknown"} vs planned ${plan.villageTag}",
        )
        if (frameTag == null || planTag == null || frameTag != planTag) {
            return abort("the fresh frame belongs to ${frame.villageTag ?: "an unknown profile"}, not ${plan.villageTag}")
        }
        if (expectedTag != null && expectedTag != planTag) {
            return abort("the active profile $expectedTag is not the planned village $planTag")
        }

        check(
            "landing frame scan",
            frame.scanId <= 0L || plan.scanId <= 0L || frame.scanId >= plan.scanId,
            "fresh scan ${frame.scanId} vs planned scan ${plan.scanId}",
        )
        if (frame.scanId in 1..plan.scanId.coerceAtLeast(1) - 1) {
            return abort("the fresh frame is older than the planned scan")
        }

        // Match by complete row identity, never by index alone.
        val matches = frame.rows.filter { row ->
            row.level == head.level &&
                row.price > 0L && head.price != null && row.price == head.price &&
                head.currency != null && row.currency.equals(head.currency, ignoreCase = true) &&
                row.count != null && head.sourceCount != null && row.count == head.sourceCount &&
                row.title != null && head.sourceCandidateId != null &&
                row.state == WallRowState.IDENTIFIED
        }
        check(
            "row present once",
            matches.size == 1,
            when {
                matches.isEmpty() -> "no row at level ${head.level} matching ${head.price} ${head.currency} x${head.sourceCount}"
                matches.size > 1 -> "${matches.size} identical rows at level ${head.level}; the target is ambiguous"
                else -> "exactly one matching row at level ${head.level}"
            },
        )
        when {
            matches.isEmpty() -> return abort("the planned row is no longer on screen; re-scan before interacting")
            matches.size > 1 -> return abort("the planned row is ambiguous on the fresh frame; refusing to pick one")
        }
        val row = matches.single()

        val plannedIndex = head.sourceListIndex
        check(
            "list position unchanged",
            plannedIndex != null && row.listIndex == plannedIndex,
            "row list index ${row.listIndex} vs planned ${plannedIndex ?: "unknown"}",
        )
        if (plannedIndex == null || row.listIndex != plannedIndex) {
            return abort("the wall list re-ordered (index ${row.listIndex} vs planned ${plannedIndex ?: "unknown"}); re-scan")
        }

        val plannedBand = frame.plannedAnchorBand
        val freshBand = frame.freshAnchorBand
        if (plannedBand != null && freshBand != null) {
            val shift = kotlin.math.abs(freshBand - plannedBand)
            check(
                "anchor stable",
                shift <= MAX_ANCHOR_SHIFT_BANDS,
                "anchor band moved $shift band(s) (maximum $MAX_ANCHOR_SHIFT_BANDS)",
            )
            if (shift > MAX_ANCHOR_SHIFT_BANDS) {
                return abort("the row's anchor moved $shift band(s); the list scrolled since the scan")
            }
        } else {
            check("anchor stable", true, "no anchor band to compare; identity and list index were verified instead")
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