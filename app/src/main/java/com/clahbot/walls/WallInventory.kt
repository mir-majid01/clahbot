package com.clahbot.walls

import java.util.Locale

/**
 * Round 4.3 Stage 1 — the wall inventory a scan actually saw, in a form a
 * person can read without decoding the raw OCR trace.
 *
 * Design rules that the scanner already enforces and this model must not
 * weaken:
 *
 *  - a row is identified by its FULL identity (level, price, currency and the
 *    observed title), never by level alone and never by price alone. Two
 *    different levels that happen to cost the same are two rows;
 *  - an unreadable field stays `null` and is rendered as "unknown". It is
 *    never coerced to `0`, to "free" or to "affordable";
 *  - detection, planner eligibility and affordability are three separate
 *    facts. A row can be detected, be eligible, and still have an unknown
 *    affordability;
 *  - `maxAffordable` is only computed when the balance is live (not stale),
 *    the price is known, the currency is gold/elixir and the reserve is
 *    known. Otherwise it is `null` with the reason retained.
 *
 * This file is pure JVM: no device, no gesture, no Android call.
 */
data class WallInventoryRow(
    /** Stable identity of this inventory row (level + price + currency + title). */
    val key: String,
    /** Current level, or null when the badge was not readable. */
    val level: Int?,
    /** Next level when the scan read it, else null. */
    val targetLevel: Int?,
    /** Pieces in this group ("Wall x N"), or null when unreadable. */
    val quantity: Int?,
    /** Displayed upgrade price for one piece, or null when unreadable. */
    val price: Long?,
    /** `gold`, `elixir`, `dark` or `unknown`; never blank. */
    val currency: String,
    /** OCR title this row was anchored on, when readable. */
    val title: String?,
    val rowState: WallRowState,
    val confidence: Float,
    /** Level, price and a gold/elixir currency were all read. */
    val readable: Boolean,
    /** The row reached IDENTIFIED at or above the configured confidence. */
    val verified: Boolean,
    /** The row passes the planner's pay-with and confidence rules. */
    val eligible: Boolean,
    /** 1-based position in the planner's ranked eligible list, or null. */
    val priority: Int?,
    /**
     * How many pieces the live balance could buy after the reserve, or null
     * when any input is unknown. `0` is a real, known answer.
     */
    val maxAffordable: Long?,
    /** Why [maxAffordable] is unknown, or null when it is known. */
    val affordabilityUnknown: String?,
    /** Why the row is not eligible, or null when it is. */
    val exclusion: String?,
    /** First list position observed for this row (deterministic ordering). */
    val listIndex: Int,
    /** Approval blocker (for example 0/5 builders or missing active profile), or null. */
    val approvalBlocker: String? = null,
) {
    /** Human one-liner used by the controller and the dashboard. */
    fun label(): String {
        val levelText = level?.let { "L$it" } ?: "Level unknown"
        val quantityText = quantity?.let { " ×$it" } ?: " ×?"
        val priceText = price?.let { formatPrice(it) } ?: "price unknown"
        val currencyText = if (currency == "unknown") "" else " $currency"
        val rank = priority?.let { " · #$it" } ?: ""
        val state = when {
            eligible && (maxAffordable == null || maxAffordable <= 0L || approvalBlocker != null) ->
                "target identified — blocked"
            eligible -> "ready for approval"
            verified -> "verified, not eligible"
            else -> "not eligible"
        }
        val affordable = when {
            maxAffordable != null -> " · can buy $maxAffordable"
            else -> " · affordability unknown"
        }
        return "$levelText$quantityText · $priceText$currencyText$rank · $state$affordable"
    }

    /** The exact reason the row cannot be approved, when it cannot. */
    fun explanation(): String? = when {
        eligible && approvalBlocker != null -> approvalBlocker
        eligible && maxAffordable != null && maxAffordable > 0L -> null
        eligible && maxAffordable == 0L -> "balance after reserve cannot buy one piece"
        eligible && affordabilityUnknown != null -> affordabilityUnknown
        !eligible -> exclusion
        else -> null
    }

    private fun formatPrice(value: Long): String =
        String.format(Locale.US, "%,d", value)
}

/** The whole visible inventory, plus the totals the panel shows. */
data class WallInventory(
    val rows: List<WallInventoryRow>,
    /** Rows whose level or price stayed unknown. */
    val unknownRows: Int,
    /** Rows that pass the planner rules. */
    val eligibleRows: Int,
    /** Pieces across rows whose quantity was readable. */
    val knownPieces: Int,
    /** Distinct levels that were read. */
    val knownLevels: Int,
) {
    val isEmpty: Boolean get() = rows.isEmpty()

    /** One-line summary for the report headline. */
    fun headline(): String {
        if (rows.isEmpty()) return "no wall rows read"
        val parts = mutableListOf<String>()
        parts += "$knownLevels level(s)"
        parts += "$eligibleRows eligible"
        if (unknownRows > 0) parts += "$unknownRows unknown"
        return parts.joinToString(" · ")
    }
}

/**
 * Builds [WallInventory] from a persisted scan report.
 *
 * Grouping uses level + price + currency + normalised title. Rows without a
 * readable level are never merged with anything: an unknown identity cannot be
 * proven equal to another unknown identity.
 */
object WallInventoryBuilder {

    fun build(
        report: AutoWallsScanReport?,
        config: WallSelectionConfig = WallSelectionConfig(),
        goldReserve: Long = 0L,
        elixirReserve: Long = 0L,
        selectedBlocker: String? = null,
    ): WallInventory {
        if (report == null || report.candidates.isEmpty()) {
            return WallInventory(emptyList(), 0, 0, 0, 0)
        }

        val eligibleIds = report.eligible.map { it.id }.toSet()
        val priorityById = report.eligible
            .mapIndexed { index, candidate -> candidate.id to index + 1 }
            .toMap()

        // Preserve list order and collapse exact duplicates that the merge
        // across viewports may still leave behind (same full identity).
        val grouped = LinkedHashMap<String, MutableList<WallCandidate>>()
        for (candidate in report.candidates) {
            grouped.getOrPut(identityKey(candidate)) { mutableListOf() } += candidate
        }

        val rows = grouped.map { (key, candidates) ->
            val first = candidates.minByOrNull { it.listIndex } ?: candidates.first()
            val level = first.level.takeIf { it > 0 }
            val price = first.price.takeIf { it > 0L }
            val currency = first.currency.lowercase(Locale.US).ifBlank { "unknown" }
            val quantities = candidates.map { it.count }
            val quantity = if (quantities.any { it == null }) {
                quantities.filterNotNull().takeIf { it.isNotEmpty() }?.sum()
            } else {
                quantities.filterNotNull().sum().takeIf { it > 0 }
            }
            val state = if (candidates.any { it.state == WallRowState.IDENTIFIED }) {
                WallRowState.IDENTIFIED
            } else if (candidates.any { it.state == WallRowState.PARTIAL }) {
                WallRowState.PARTIAL
            } else {
                WallRowState.UNCERTAIN
            }
            val confidence = candidates.maxOfOrNull { it.confidence } ?: 0f
            val readable = level != null && price != null && currency in CURRENCIES
            val verified = state == WallRowState.IDENTIFIED &&
                level != null && confidence >= config.minConfidence
            val eligible = verified && price != null &&
                candidates.any { it.id in eligibleIds } &&
                WallSelection.matchesCurrency(currency, config.currency)
            val priority = candidates
                .mapNotNull { priorityById[it.id] }
                .minOrNull()

            val goldVerified =
                !report.goldStale && report.goldState == BalanceState.READABLE_AND_VERIFIED
            val elixirVerified =
                !report.elixirStale && report.elixirState == BalanceState.READABLE_AND_VERIFIED
            val balance = when (currency) {
                "gold" -> report.goldBalance.takeIf { goldVerified }
                "elixir" -> report.elixirBalance.takeIf { elixirVerified }
                else -> null
            }
            val reserve = when (currency) {
                "gold" -> goldReserve
                "elixir" -> elixirReserve
                else -> null
            }
            val affordabilityUnknown = when {
                currency !in CURRENCIES -> "currency is not gold or elixir"
                price == null -> "price unknown"
                balance == null -> when {
                    currency == "gold" && report.goldBalance != null && !report.goldStale &&
                        report.goldState == BalanceState.READABLE_BUT_UNVERIFIED ->
                        "gold balance unverified"
                    currency == "elixir" && report.elixirBalance != null && !report.elixirStale &&
                        report.elixirState == BalanceState.READABLE_BUT_UNVERIFIED ->
                        "elixir balance unverified"
                    else -> "$currency balance unknown or stale"
                }
                reserve == null -> "reserve unknown"
                else -> null
            }
            val maxAffordable = if (affordabilityUnknown == null) {
                val spendable = (balance!! - reserve!!).coerceAtLeast(0L)
                spendable / price!!
            } else {
                null
            }

            val exclusion = when {
                eligible -> null
                state != WallRowState.IDENTIFIED ->
                    "row is ${state.label}: level, price or currency not fully read"
                level == null -> "level unreadable"
                price == null -> "price unreadable"
                currency !in CURRENCIES -> "currency '$currency' is not gold or elixir"
                !WallSelection.matchesCurrency(currency, config.currency) ->
                    "currency $currency is not the selected pay-with option"
                confidence < config.minConfidence ->
                    "confidence ${String.format(Locale.US, "%.2f", confidence)} is below " +
                        String.format(Locale.US, "%.2f", config.minConfidence)
                else -> "not in the planner's eligible set"
            }

            val blockerForRow = if (eligible && candidates.any { it.id == report.selected?.id }) {
                selectedBlocker
            } else {
                null
            }
            WallInventoryRow(
                key = key,
                level = level,
                targetLevel = first.targetLevel?.takeIf { it > 0 },
                quantity = quantity,
                price = price,
                currency = currency,
                title = first.title,
                rowState = state,
                confidence = confidence,
                readable = readable,
                verified = verified,
                eligible = eligible,
                priority = priority,
                maxAffordable = maxAffordable,
                affordabilityUnknown = affordabilityUnknown,
                exclusion = exclusion,
                listIndex = first.listIndex,
                approvalBlocker = blockerForRow,
            )
        }.sortedWith(compareBy({ it.listIndex }, { it.level ?: Int.MAX_VALUE }))

        return WallInventory(
            rows = rows,
            unknownRows = rows.count { it.level == null || it.price == null },
            eligibleRows = rows.count { it.eligible },
            knownPieces = rows.sumOf { it.quantity ?: 0 },
            knownLevels = rows.mapNotNull { it.level }.distinct().size,
        )
    }

    /**
     * The full identity of one row. Level and price are both included, so two
     * levels at the same price never merge; an unreadable level falls back to
     * the candidate id so unknown rows never merge with each other.
     */
    private fun identityKey(candidate: WallCandidate): String {
        val level = candidate.level.takeIf { it > 0 }
        if (level == null) return "id:${candidate.id}"
        val price = candidate.price.takeIf { it > 0L }?.toString() ?: "?"
        val currency = candidate.currency.lowercase(Locale.US).ifBlank { "unknown" }
        val title = candidate.title?.lowercase(Locale.US)
            ?.replace('×', 'x')
            ?.filter { it.isLetterOrDigit() }
            ?: "?"
        return "L$level|$price|$currency|$title"
    }

    private val CURRENCIES = setOf("gold", "elixir")
}
