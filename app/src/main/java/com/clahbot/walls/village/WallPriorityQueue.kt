package com.clahbot.walls.village

import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallCurrency
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelection
import com.clahbot.walls.WallSelectionConfig
import com.clahbot.walls.WallSelectionStrategy
import java.util.Locale

/**
 * Round 4.3 Stage 5 — affordability inputs for the priority planner.
 *
 * The planner may only queue a level it can actually pay for. That requires
 * four verified inputs: the price, the currency, the live balance for that
 * currency, and the reserve that must remain. A stale or missing balance is
 * `unknown`, never zero, and an unknown affordability makes the level
 * ineligible (fail-closed). [maxAffordable] is only computed when every input
 * is known.
 */
data class WallAffordability(
    val goldBalance: Long? = null,
    val elixirBalance: Long? = null,
    val goldStale: Boolean = false,
    val elixirStale: Boolean = false,
    val goldReserve: Long = 0L,
    val elixirReserve: Long = 0L,
) {
    /** Live balance for [currency], or null when unknown/stale/other. */
    fun balanceFor(currency: String?): Long? = when (currency) {
        "gold" -> goldBalance.takeIf { !goldStale }
        "elixir" -> elixirBalance.takeIf { !elixirStale }
        else -> null
    }

    fun reserveFor(currency: String?): Long? = when (currency) {
        "gold" -> goldReserve.coerceAtLeast(0L)
        "elixir" -> elixirReserve.coerceAtLeast(0L)
        else -> null
    }

    /** Pieces the balance could buy after the reserve, or null when unknown. */
    fun maxAffordable(price: Long?, currency: String?): Long? {
        val unit = price?.takeIf { it > 0L } ?: return null
        val balance = balanceFor(currency) ?: return null
        val reserve = reserveFor(currency) ?: return null
        return (balance - reserve).coerceAtLeast(0L) / unit
    }

    /** Exact reason this level is not affordable, or null when it is. */
    fun reason(price: Long?, currency: String?): String? {
        val unit = price?.takeIf { it > 0L }
            ?: return "affordability unknown: upgrade price was not read"
        val currencyName = currency?.takeIf { it == "gold" || it == "elixir" }
            ?: return "affordability unknown: currency was not read as gold or elixir"
        val balance = balanceFor(currencyName)
            ?: return "affordability unknown: $currencyName balance was not verified"
        val reserve = reserveFor(currencyName)
            ?: return "affordability unknown: $currencyName reserve was not read"
        val spendable = (balance - reserve).coerceAtLeast(0L)
        return if (spendable < unit) {
            "not affordable: $currencyName after reserve ($spendable) cannot cover $unit"
        } else {
            null
        }
    }
}

/**
 * One level the planner still has pieces at, with whatever the latest read-only
 * scan actually saw for it.
 *
 * [price] and [currency] are **observed** values only. The planner never
 * estimates a wall price: an unpriced level is queued but ineligible, and the
 * authorization layer refuses to tap it.
 */
data class WallQueueItem(
    /** Current wall level of the pieces; the upgrade target is [targetLevel]. */
    val level: Int,
    val targetLevel: Int,
    /** Pieces the profile model still expects at [level]. */
    val remaining: Int,
    /** Observed upgrade price for one piece, or null when unreadable. */
    val price: Long?,
    /** Observed payment currency ("gold"/"elixir"), or null when unreadable. */
    val currency: String?,
    /** Confidence of the row this level's data came from. */
    val confidence: Float,
    /** Completeness of that row, when one was seen at all. */
    val rowState: WallRowState?,
    /** Exact scan row used as the source for this level's observed values. */
    val sourceCandidateId: String? = null,
    /** List position of that exact source row, used for full identity checks. */
    val sourceListIndex: Int? = null,
    /** Displayed piece count of that exact source row, when readable. */
    val sourceCount: Int? = null,
    /**
     * Round 4.3 Stage 5: pieces this level's price could still buy after the
     * reserve, when price, currency, balance and reserve are all verified.
     * Null means unknown — never zero and never "affordable".
     */
    val maxAffordable: Long? = null,
    /** True only when every preference check passed. */
    val eligible: Boolean,
    /** Why this level cannot be tapped yet; empty when [eligible]. */
    val reasons: List<String>,
)

/**
 * Ordered upgrade plan for one imported profile (Round 3.5 Stage C).
 *
 * [items] is the whole queue: eligible levels first, in the user's chosen
 * priority order, then ineligible levels with their reasons. [head] is the one
 * level the runtime would act on next; null means nothing may be tapped.
 *
 * [villageTag] and [scanId] bind the plan to the exact profile and scan it was
 * computed from, so a stale plan can never authorize a tap on a different
 * village or a later frame.
 */
data class WallQueuePlan(
    val villageTag: String,
    val scanId: Long,
    /** Process-session identity of the live scan that produced this plan. */
    val sessionId: String = "",
    val items: List<WallQueueItem>,
    val head: WallQueueItem?,
    /** Live levels the imported inventory does not contain; never queued. */
    val unexpectedLevels: List<Int>,
    /** Maximum wall level allowed by the imported town hall, when known. */
    val maxWallLevel: Int? = null,
    /**
     * Pieces still below [maxWallLevel]. Zero at max pieces, and equal to the
     * whole expected inventory when the town hall is unknown (nothing is known
     * to be finished).
     */
    val remainingBelowMax: Int = 0,
    val notes: List<String>,
) {
    val eligible: List<WallQueueItem> get() = items.filter { it.eligible }
    val eligibleCount: Int get() = items.count { it.eligible }
    val totalRemaining: Int get() = items.sumOf { it.remaining }
}

/**
 * Profile-driven priority queue (JVM-pure).
 *
 * The expected inventory comes from the imported export adjusted by VERIFIED
 * upgrade history ([WallInventoryMath.expectedAfterVerified]) — the same math
 * reconciliation uses, so the two cannot disagree about remaining pieces.
 *
 * Ordering deliberately delegates to [WallSelection.rank] over one synthetic
 * candidate per level. That makes the queue and the existing single-wall
 * chooser apply the identical strategy, confidence and pay-with rules; this
 * file adds no second notion of "cheapest" or "eligible".
 *
 * There is no device, no gesture and no tap in this file. It only sorts
 * numbers and observed prices.
 */
object WallPriorityQueue {

    /**
     * @param preferredLevels optional user-pinned level order applied ahead of
     *   the configured strategy. Empty (the default) means strategy-only, so
     *   existing behavior is unchanged.
     */
    fun plan(
        village: NormalizedVillage,
        progress: WallProgress,
        scanRows: List<WallCandidate> = emptyList(),
        selection: WallSelectionConfig = WallSelectionConfig(),
        scanId: Long = 0L,
        sessionId: String = "",
        preferredLevels: List<Int> = emptyList(),
        /**
         * Round 4.3 Stage 5: verified balances and reserves. When null the
         * planner keeps its old "detection only" behavior and every level is
         * still eligible on identity grounds; production always passes the
         * live values so an unaffordable level is queued but never selected.
         */
        affordability: WallAffordability? = null,
    ): WallQueuePlan {
        val notes = mutableListOf<String>()
        val expected = WallInventoryMath.expectedAfterVerified(village, progress)
        val remaining = WallInventoryMath.remainingBelowMax(village, progress)
        notes += expected.notes

        if (village.walls.isEmpty()) {
            notes += "the imported profile has no home-village walls"
        }
        if (progress.uncertain) {
            notes += "profile progress is marked uncertain; reconcile the export before upgrading"
        }
        if (!expected.historyConsistent) {
            notes += "verified upgrade history exceeds the imported inventory; progress is inconsistent"
        }
        if (scanRows.isEmpty()) {
            notes += "no live rows in this scan: no price is known, so nothing can be authorized"
        }
        if (affordability != null) {
            val unknown = buildList {
                if (affordability.goldBalance == null || affordability.goldStale) add("gold")
                if (affordability.elixirBalance == null || affordability.elixirStale) add("elixir")
            }
            if (unknown.isNotEmpty()) {
                notes += "no verified balance for ${unknown.joinToString(", ")}: " +
                    "levels priced in those currencies are queued but never selected"
            }
        }

        // One representative row per level: the most complete, then the most
        // confident, then the earliest in the list (deterministic).
        val byLevel = scanRows.filter { it.level > 0 }.groupBy { it.level }
        fun representative(level: Int): WallCandidate? = byLevel[level]
            ?.sortedWith(
                compareByDescending<WallCandidate> { it.state == WallRowState.IDENTIFIED }
                    .thenByDescending { it.confidence }
                    .thenBy { it.listIndex }
            )
            ?.firstOrNull()

        val items = expected.counts.entries
            .sortedBy { it.key }
            .map { (level, remaining) ->
                val row = representative(level)
                val price = row?.price?.takeIf { it > 0L }
                val currency = row?.currency
                    ?.lowercase(Locale.US)
                    ?.takeIf { it == "gold" || it == "elixir" }
                val state = row?.state
                val confidence = row?.confidence ?: 0f
                val maxAffordable = affordability?.maxAffordable(price, currency)
                val reasons = mutableListOf<String>()

                if (progress.uncertain) {
                    reasons += "profile progress is marked uncertain; reconcile the export before upgrading"
                }
                if (!expected.historyConsistent) {
                    reasons += "verified upgrade history exceeds the imported inventory; progress is inconsistent"
                }
                if (row == null) {
                    reasons += "level $level still has $remaining piece(s) but the scan showed no row for it"
                } else {
                    if (state != WallRowState.IDENTIFIED) {
                        reasons += "row is ${state?.label ?: "unreadable"}"
                    }
                    if (price == null) reasons += "upgrade price not readable"
                    if (currency == null) {
                        reasons += "currency is not readable as gold or elixir"
                    } else if (!WallSelection.matchesCurrency(currency, selection.currency)) {
                        reasons += "currency $currency is not the selected pay-with option"
                    }
                    if (confidence < selection.minConfidence) {
                        reasons += "confidence ${format(confidence)} is below ${format(selection.minConfidence)}"
                    }
                    if (affordability != null) {
                        affordability.reason(price, currency)?.let { reasons += it }
                    }
                }

                WallQueueItem(
                    level = level,
                    targetLevel = level + 1,
                    remaining = remaining,
                    price = price,
                    currency = currency,
                    confidence = confidence,
                    rowState = state,
                    sourceCandidateId = row?.id,
                    sourceListIndex = row?.listIndex,
                    sourceCount = row?.count,
                    maxAffordable = maxAffordable,
                    eligible = reasons.isEmpty(),
                    reasons = reasons.toList(),
                )
            }

        // Order eligible levels through the real selection comparator.
        val synthetic = items.filter { it.eligible }.map { item ->
            WallCandidate(
                id = "level-${item.level}",
                level = item.level,
                price = item.price ?: 0L,
                currency = item.currency ?: "",
                listIndex = byLevel[item.level]?.minOf { it.listIndex } ?: item.level,
                confidence = item.confidence,
                count = item.remaining,
                title = "Wall x ${item.remaining}",
                state = WallRowState.IDENTIFIED,
            )
        }
        val rankedLevels = WallSelection.rank(synthetic, selection).map { candidate ->
            candidate.id.removePrefix("level-").toInt()
        }
        val byLevelItem = items.associateBy { it.level }
        var orderedEligible = rankedLevels.mapNotNull { byLevelItem[it] }

        val preferred = preferredLevels.distinct()
            .mapNotNull { level -> orderedEligible.firstOrNull { it.level == level } }
        if (preferred.isNotEmpty()) {
            orderedEligible = preferred + orderedEligible.filter { item -> preferred.none { it.level == item.level } }
            notes += "user priority order applied: ${preferred.joinToString(", ") { "level ${it.level}" }}"
        }

        val ineligible = items.filter { !it.eligible }.sortedBy { it.level }
        val queue = orderedEligible + ineligible

        val unexpected = byLevel.keys.filter { expected.counts[it] == null }.sorted()
        if (unexpected.isNotEmpty()) {
            notes += "live level(s) ${unexpected.joinToString(", ")} are not in the imported inventory; " +
                "they are shown for reconciliation only and never queued"
        }

        // A level the scan saw but the export lacks still gets a note per row.
        for (level in unexpected) {
            val price = representative(level)?.price
            notes += "unexpected level $level was observed" +
                (price?.let { " at price $it" } ?: " with no readable price")
        }

        val plan = WallQueuePlan(
            villageTag = village.tag,
            scanId = scanId,
            sessionId = sessionId,
            items = queue,
            head = orderedEligible.firstOrNull(),
            unexpectedLevels = unexpected,
            maxWallLevel = remaining.maxWallLevel,
            remainingBelowMax = remaining.remaining,
            notes = notes.toList(),
        )

        if (plan.head == null && queue.isNotEmpty()) {
            notes += "queue has no eligible head: ${queue.first().reasons.firstOrNull() ?: "no readable upgrade row"}"
        }
        if (plan.head?.price != null) {
            notes += "next target: level ${plan.head.level} → ${plan.head.targetLevel} at ${plan.head.price} " +
                "${plan.head.currency} (${plan.head.remaining} piece(s) left)"
        }
        return plan.copy(notes = notes.toList())
    }

    /** Compact one-line plan summary for logs and the planner header. */
    fun summary(plan: WallQueuePlan): String {
        val head = plan.head
        val target = head?.let { "next L${it.level}→${it.targetLevel} ${it.price} ${it.currency}" }
            ?: "no eligible target"
        return "$target · ${plan.eligibleCount} eligible level(s) · ${plan.totalRemaining} piece(s) left"
    }

    private fun format(value: Float): String = String.format(Locale.US, "%.2f", value)
}
