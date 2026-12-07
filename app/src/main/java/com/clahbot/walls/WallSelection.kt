package com.clahbot.walls

/**
 * How completely one visual row was read. Only [IDENTIFIED] rows carry a whole
 * identity (title, level, price and currency) and may be selected; the other
 * states are surfaced separately so an unreadable row is never mistaken for a
 * cheap wall or for "the bottom of the list".
 */
enum class WallRowState {
    /** Title + level + single price + currency were all read from the same row. */
    IDENTIFIED,
    /** The wall row was read but a price or currency is missing. */
    PARTIAL,
    /** The title was read but the level or the price is ambiguous. */
    UNCERTAIN;

    val label: String
        get() = when (this) {
            IDENTIFIED -> "identified"
            PARTIAL -> "partial"
            UNCERTAIN -> "uncertain"
        }
}

/** One detected wall-upgrade candidate from the Buildings & Heroes list (PRD §3.3). */
data class WallCandidate(
    /** Stable identity for this list entry (row key), not a screen coordinate. */
    val id: String,
    val level: Int,
    val targetLevel: Int? = null,
    /** Actual displayed upgrade price for this candidate. */
    val price: Long,
    /** Payment currency read from the entry ("gold", "elixir", "dark"). */
    val currency: String,
    /** Position in the current upgrade list; the deterministic tie-breaker. */
    val listIndex: Int,
    /** Recognition confidence for identity + price, 0..1. */
    val confidence: Float,
    /** Walls in this level group ("Wall x N"); null when the label is unreadable. */
    val count: Int? = null,
    /** The OCR title this row was anchored on ("Wall x 317"). */
    val title: String? = null,
    /** How completely this row was read; only IDENTIFIED rows are selectable. */
    val state: WallRowState = WallRowState.IDENTIFIED,
    /** Set when independent level sources (screen badge vs profile) disagree. */
    val levelConflict: String? = null,
    /** Human-readable detail for partial/uncertain rows (e.g., readable fields vs missing ones). */
    val identityDetail: String? = null
)

/** How eligible walls are prioritised (PRD §2.2). Default is Cheapest first. */
enum class WallSelectionStrategy {
    CHEAPEST_FIRST,
    HIGHEST_LEVEL_FIRST,
    LOWEST_LEVEL_FIRST,
    FIRST_IN_LIST,
    CUSTOM
}

/** One step in a Custom priority order. */
enum class WallCriterion { CHEAPEST, HIGHEST_LEVEL, LOWEST_LEVEL }

/** Which displayed currency a wall row may use (PRD §5.3). */
enum class WallCurrency { GOLD, ELIXIR, BOTH }

data class WallSelectionConfig(
    val strategy: WallSelectionStrategy = WallSelectionStrategy.CHEAPEST_FIRST,
    /** Ordered criteria, only used when [strategy] is CUSTOM. */
    val customOrder: List<WallCriterion> = emptyList(),
    /** Pay-with setting: only consider rows shown in this currency. */
    val currency: WallCurrency = WallCurrency.BOTH,
    /** Candidates below this confidence are never selected (PRD §2.2, §3.3). */
    val minConfidence: Float = 0.6f,
    /**
     * Round 4.4 Stage 6: which currency is spent FIRST when both are eligible.
     * This is an ORDERING preference — [currency] above still decides which
     * rows may be used at all. It authorizes no spend.
     */
    val preferredCurrency: WallPreferredCurrency = WallPreferredCurrency.BOTH_AUTOMATIC,
    /**
     * Round 4.4 Stage 6: let the automatic choice decide the currency from the
     * verified balances, the storage capacity and the reserves. When it is off,
     * [preferredCurrency] decides. When it is on and no balance is verified,
     * [preferredCurrency] still decides and the reason says so.
     */
    val smartCurrency: Boolean = false,
)

/**
 * Ranks wall-upgrade candidates by the user's configured strategy. It never
 * guesses: candidates below the confidence threshold are dropped, and equal
 * ranks fall back to the current list order so the choice is deterministic.
 * No fixed screen coordinate is involved — the ranking runs over detected
 * candidates (PRD §2.2).
 *
 * Round 4.4 Stage 6: the currency preference is the FIRST ranking key, so
 * "gold first" really spends gold before elixir. It never changes WHICH rows
 * are eligible — the Pay-with filter does that.
 */
object WallSelection {

    fun eligibleCandidates(candidates: List<WallCandidate>, config: WallSelectionConfig): List<WallCandidate> =
        candidates.filter {
            it.state == WallRowState.IDENTIFIED &&
                it.level > 0 &&
                it.price > 0L &&
                it.confidence >= config.minConfidence &&
                matchesCurrency(it.currency, config.currency)
        }

    /**
     * Unknown/other currencies are never selected — only the chosen gold/elixir.
     * Public so the profile planner ([com.clahbot.walls.village.WallPriorityQueue])
     * applies exactly this rule instead of a second copy.
     */
    fun matchesCurrency(currency: String, filter: WallCurrency): Boolean = when (filter) {
        WallCurrency.GOLD -> currency == "gold"
        WallCurrency.ELIXIR -> currency == "elixir"
        WallCurrency.BOTH -> currency == "gold" || currency == "elixir"
    }

    fun rank(
        candidates: List<WallCandidate>,
        config: WallSelectionConfig,
        preferred: WallCurrency? = null
    ): List<WallCandidate> {
        val eligible = eligibleCandidates(candidates, config)
        if (eligible.isEmpty()) return emptyList()
        return eligible.sortedWith(comparator(config, preferred))
    }

    fun select(
        candidates: List<WallCandidate>,
        config: WallSelectionConfig,
        preferred: WallCurrency? = null
    ): WallCandidate? = rank(candidates, config, preferred).firstOrNull()

    /**
     * The currency preference is the first key of the ranking. Rows in the
     * preferred currency come first; everything else keeps the user's strategy
     * order. A null preference (or "Both") leaves the order untouched.
     */
    private fun currencyComparator(preferred: WallCurrency?): Comparator<WallCandidate> {
        val target = when (preferred) {
            WallCurrency.GOLD -> "gold"
            WallCurrency.ELIXIR -> "elixir"
            else -> null
        } ?: return compareBy<WallCandidate> { 0 }
        // 0 sorts before 1, so the preferred currency comes first.
        return compareBy { candidate ->
            if (candidate.currency.equals(target, ignoreCase = true)) 0 else 1
        }
    }

    private fun comparator(
        config: WallSelectionConfig,
        preferred: WallCurrency?
    ): Comparator<WallCandidate> {
        val listOrder: Comparator<WallCandidate> = compareBy { it.listIndex }
        val strategyOrder: Comparator<WallCandidate> = when (config.strategy) {
            WallSelectionStrategy.CHEAPEST_FIRST ->
                compareBy<WallCandidate> { it.price }

            WallSelectionStrategy.HIGHEST_LEVEL_FIRST ->
                compareByDescending<WallCandidate> { it.level }

            WallSelectionStrategy.LOWEST_LEVEL_FIRST ->
                compareBy<WallCandidate> { it.level }

            WallSelectionStrategy.FIRST_IN_LIST -> listOrder

            WallSelectionStrategy.CUSTOM -> {
                val order = config.customOrder.ifEmpty { listOf(WallCriterion.CHEAPEST) }
                order.map { criterion ->
                    when (criterion) {
                        WallCriterion.CHEAPEST -> compareBy<WallCandidate> { it.price }
                        WallCriterion.HIGHEST_LEVEL -> compareByDescending<WallCandidate> { it.level }
                        WallCriterion.LOWEST_LEVEL -> compareBy<WallCandidate> { it.level }
                    }
                }.reduce { acc, next -> acc.then(next) }
            }
        }
        return currencyComparator(preferred).then(strategyOrder).then(listOrder)
    }
}
