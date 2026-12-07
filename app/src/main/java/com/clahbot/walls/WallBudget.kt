package com.clahbot.walls

/**
 * Upgrade mode chosen by the user for one AutoClash Run action.
 * [ONE_WALL] is the safe default and stops after completing one verified wall.
 * [BUDGET_MODE] upgrades individual walls sequentially one at a time until
 * reserves, per-run caps, wall count limits, builders, or eligible walls run out.
 */
enum class WallUpgradeMode {
    ONE_WALL,
    BUDGET_MODE;

    val label: String
        get() = when (this) {
            ONE_WALL -> "One wall"
            BUDGET_MODE -> "Budget mode"
        }
}

/** High-level currency choice surfaced in spending controls. */
enum class WallCurrencyPolicy {
    GOLD_ONLY,
    ELIXIR_ONLY,
    SMART_SELECTION;

    val label: String
        get() = when (this) {
            GOLD_ONLY -> "Gold only"
            ELIXIR_ONLY -> "Elixir only"
            SMART_SELECTION -> "Smart selection"
        }

    fun toSelectionConfig(base: WallSelectionConfig): WallSelectionConfig = when (this) {
        GOLD_ONLY -> base.copy(
            currency = WallCurrency.GOLD,
            preferredCurrency = WallPreferredCurrency.GOLD_FIRST,
            smartCurrency = false,
        )
        ELIXIR_ONLY -> base.copy(
            currency = WallCurrency.ELIXIR,
            preferredCurrency = WallPreferredCurrency.ELIXIR_FIRST,
            smartCurrency = false,
        )
        SMART_SELECTION -> base.copy(
            currency = WallCurrency.BOTH,
            preferredCurrency = WallPreferredCurrency.BOTH_AUTOMATIC,
            smartCurrency = true,
        )
    }

    companion object {
        fun fromSelection(selection: WallSelectionConfig): WallCurrencyPolicy = when (selection.currency) {
            WallCurrency.GOLD -> GOLD_ONLY
            WallCurrency.ELIXIR -> ELIXIR_ONLY
            WallCurrency.BOTH -> SMART_SELECTION
        }
    }
}

/** Effective spending policy combining upgrade mode, currency, reserves, and limits. */
data class WallSpendingPolicy(
    val upgradeMode: WallUpgradeMode,
    val currencyPolicy: WallCurrencyPolicy,
    val goldReserve: Long,
    val elixirReserve: Long,
    val maxGoldSpendPerRun: Long?,
    val maxElixirSpendPerRun: Long?,
    val useAllAvailableAboveReserves: Boolean,
    val maxWallsPerRun: Int?,
    val maxTotalSpendPerRun: Long?,
) {
    companion object {
        fun from(config: AutoWallsConfig, trigger: WallTriggerConfig): WallSpendingPolicy =
            WallSpendingPolicy(
                upgradeMode = config.upgradeMode,
                currencyPolicy = WallCurrencyPolicy.fromSelection(config.selection),
                goldReserve = trigger.goldReserve.coerceAtLeast(0L),
                elixirReserve = trigger.elixirReserve.coerceAtLeast(0L),
                maxGoldSpendPerRun = trigger.maxGoldSpendPerRun?.takeIf { it >= 0L },
                maxElixirSpendPerRun = trigger.maxElixirSpendPerRun?.takeIf { it >= 0L },
                useAllAvailableAboveReserves = trigger.useAllAvailableAboveReserves,
                maxWallsPerRun = if (config.upgradeMode == WallUpgradeMode.ONE_WALL) {
                    1
                } else {
                    trigger.maxUpgradesPerRun?.takeIf { it >= 1 }
                },
                maxTotalSpendPerRun = trigger.maxTotalSpendPerRun?.takeIf { it >= 0L },
            )
    }
}

/**
 * Verified live budget snapshot recalculated before every wall attempt.
 * A null remaining amount indicates an unverified or unreadable live balance;
 * it is never fabricated from storage capacity guesses or stale reads.
 */
data class WallBudgetSnapshot(
    val policy: WallSpendingPolicy,
    val goldBalance: Long?,
    val goldState: BalanceState,
    val elixirBalance: Long?,
    val elixirState: BalanceState,
    val goldSpentSoFar: Long = 0L,
    val elixirSpentSoFar: Long = 0L,
    val upgradesCompleted: Int = 0,
    val goldAboveReserve: Long?,
    val elixirAboveReserve: Long?,
    val remainingGoldBudget: Long?,
    val remainingElixirBudget: Long?,
    val remainingTotalBudget: Long?,
    val remainingWalls: Int?,
) {
    val totalSpentSoFar: Long get() = goldSpentSoFar + elixirSpentSoFar

    fun canCompleteAnotherWall(): Boolean = remainingWalls == null || remainingWalls > 0

    fun budgetLine(): String {
        val goldText = when {
            !policyAllowsCurrency("gold") -> "off"
            remainingGoldBudget != null -> AutoWallsScan.priceLabel(remainingGoldBudget)
            else -> "unverified"
        }
        val elixirText = when {
            !policyAllowsCurrency("elixir") -> "off"
            remainingElixirBudget != null -> AutoWallsScan.priceLabel(remainingElixirBudget)
            else -> "unverified"
        }
        val wallsText = remainingWalls?.let { "$upgradesCompleted/${upgradesCompleted + it}" }
            ?: "$upgradesCompleted/∞"
        val totalCapText = remainingTotalBudget?.let {
            " · cap left ${AutoWallsScan.priceLabel(it)}"
        }.orEmpty()
        return "Budget left: Gold $goldText · Elixir $elixirText$totalCapText · Walls $wallsText"
    }

    fun policyAllowsCurrency(currency: String): Boolean = when (policy.currencyPolicy) {
        WallCurrencyPolicy.GOLD_ONLY -> currency == "gold"
        WallCurrencyPolicy.ELIXIR_ONLY -> currency == "elixir"
        WallCurrencyPolicy.SMART_SELECTION -> currency == "gold" || currency == "elixir"
    }
}

data class WallBudgetAffordability(
    val allowed: Boolean,
    val reason: String? = null,
)

/**
 * Pure, fail-closed spending budget calculator and candidate selector for both
 * One-wall and Budget modes.
 */
object WallBudget {

    fun snapshot(
        config: AutoWallsConfig,
        trigger: WallTriggerConfig,
        counters: WallCounters.Reading,
        goldSpentSoFar: Long = 0L,
        elixirSpentSoFar: Long = 0L,
        upgradesCompleted: Int = 0,
    ): WallBudgetSnapshot {
        val policy = WallSpendingPolicy.from(config, trigger)
        val goldVerified = counters.goldState() == BalanceState.READABLE_AND_VERIFIED && counters.gold != null
        val elixirVerified = counters.elixirState() == BalanceState.READABLE_AND_VERIFIED && counters.elixir != null

        val goldAboveReserve = if (goldVerified) {
            (counters.gold!! - policy.goldReserve).coerceAtLeast(0L)
        } else {
            null
        }
        val elixirAboveReserve = if (elixirVerified) {
            (counters.elixir!! - policy.elixirReserve).coerceAtLeast(0L)
        } else {
            null
        }

        val totalSpent = (goldSpentSoFar + elixirSpentSoFar).coerceAtLeast(0L)
        val remainingTotalCap = policy.maxTotalSpendPerRun?.let { (it - totalSpent).coerceAtLeast(0L) }
        val remainingWalls = policy.maxWallsPerRun?.let { (it - upgradesCompleted).coerceAtLeast(0) }

        val goldPerCurrencyCap = if (policy.useAllAvailableAboveReserves) {
            null
        } else {
            policy.maxGoldSpendPerRun?.let { (it - goldSpentSoFar).coerceAtLeast(0L) }
        }
        val elixirPerCurrencyCap = if (policy.useAllAvailableAboveReserves) {
            null
        } else {
            policy.maxElixirSpendPerRun?.let { (it - elixirSpentSoFar).coerceAtLeast(0L) }
        }

        val remainingGold = computeRemainingCurrencyBudget(
            currency = "gold",
            policy = policy,
            aboveReserve = goldAboveReserve,
            perCurrencyCap = goldPerCurrencyCap,
            remainingTotalCap = remainingTotalCap,
            remainingWalls = remainingWalls,
        )
        val remainingElixir = computeRemainingCurrencyBudget(
            currency = "elixir",
            policy = policy,
            aboveReserve = elixirAboveReserve,
            perCurrencyCap = elixirPerCurrencyCap,
            remainingTotalCap = remainingTotalCap,
            remainingWalls = remainingWalls,
        )

        return WallBudgetSnapshot(
            policy = policy,
            goldBalance = counters.gold,
            goldState = counters.goldState(),
            elixirBalance = counters.elixir,
            elixirState = counters.elixirState(),
            goldSpentSoFar = goldSpentSoFar,
            elixirSpentSoFar = elixirSpentSoFar,
            upgradesCompleted = upgradesCompleted,
            goldAboveReserve = goldAboveReserve,
            elixirAboveReserve = elixirAboveReserve,
            remainingGoldBudget = remainingGold,
            remainingElixirBudget = remainingElixir,
            remainingTotalBudget = remainingTotalCap,
            remainingWalls = remainingWalls,
        )
    }

    private fun computeRemainingCurrencyBudget(
        currency: String,
        policy: WallSpendingPolicy,
        aboveReserve: Long?,
        perCurrencyCap: Long?,
        remainingTotalCap: Long?,
        remainingWalls: Int?,
    ): Long? {
        val enabled = when (policy.currencyPolicy) {
            WallCurrencyPolicy.GOLD_ONLY -> currency == "gold"
            WallCurrencyPolicy.ELIXIR_ONLY -> currency == "elixir"
            WallCurrencyPolicy.SMART_SELECTION -> true
        }
        if (!enabled) return 0L
        if (remainingWalls != null && remainingWalls <= 0) return 0L
        if (aboveReserve == null) return null
        var allowed = aboveReserve
        if (perCurrencyCap != null) allowed = minOf(allowed, perCurrencyCap)
        if (remainingTotalCap != null) allowed = minOf(allowed, remainingTotalCap)
        return allowed.coerceAtLeast(0L)
    }

    /**
     * Checks whether [candidate] can be paid for right now within verified balances,
     * configured reserves, per-currency run limits, total spend limit, and wall limit.
     */
    fun canAfford(snapshot: WallBudgetSnapshot, candidate: WallCandidate): WallBudgetAffordability {
        if (candidate.price <= 0L) {
            return WallBudgetAffordability(false, "wall price is unreadable")
        }
        if (snapshot.remainingWalls != null && snapshot.remainingWalls <= 0) {
            return WallBudgetAffordability(
                false,
                "max walls per run reached (${snapshot.policy.maxWallsPerRun})"
            )
        }
        val currency = candidate.currency.lowercase()
        if (!snapshot.policyAllowsCurrency(currency)) {
            return WallBudgetAffordability(
                false,
                "$currency is disabled by ${snapshot.policy.currencyPolicy.label}"
            )
        }
        if (snapshot.remainingTotalBudget != null && snapshot.remainingTotalBudget < candidate.price) {
            return WallBudgetAffordability(
                false,
                "total run spend limit reached (${AutoWallsScan.priceLabel(snapshot.remainingTotalBudget)} left, needs ${AutoWallsScan.priceLabel(candidate.price)})"
            )
        }
        val (balance, state, reserve, aboveReserve, cap, remainingBudget) = when (currency) {
            "gold" -> CurrencyBudgetFields(
                snapshot.goldBalance,
                snapshot.goldState,
                snapshot.policy.goldReserve,
                snapshot.goldAboveReserve,
                if (snapshot.policy.useAllAvailableAboveReserves) null else snapshot.policy.maxGoldSpendPerRun,
                snapshot.remainingGoldBudget,
            )
            "elixir" -> CurrencyBudgetFields(
                snapshot.elixirBalance,
                snapshot.elixirState,
                snapshot.policy.elixirReserve,
                snapshot.elixirAboveReserve,
                if (snapshot.policy.useAllAvailableAboveReserves) null else snapshot.policy.maxElixirSpendPerRun,
                snapshot.remainingElixirBudget,
            )
            else -> return WallBudgetAffordability(false, "unsupported wall payment '$currency'")
        }
        if (state != BalanceState.READABLE_AND_VERIFIED || balance == null || aboveReserve == null || remainingBudget == null) {
            return WallBudgetAffordability(false, "$currency balance is ${state.label}")
        }
        if (aboveReserve < candidate.price) {
            return WallBudgetAffordability(
                false,
                "$currency reserve protected (${AutoWallsScan.priceLabel(balance)} - ${AutoWallsScan.priceLabel(reserve)} reserve = ${AutoWallsScan.priceLabel(aboveReserve)} < ${AutoWallsScan.priceLabel(candidate.price)})"
            )
        }
        if (cap != null && remainingBudget < candidate.price) {
            return WallBudgetAffordability(
                false,
                "max $currency spend per run reached (${AutoWallsScan.priceLabel(remainingBudget)} left)"
            )
        }
        return WallBudgetAffordability(true)
    }

    /**
     * Picks the preferred affordable currency order according to [WallCurrencyPolicy]
     * and remaining verified budget above reserves & caps (without assuming capacity).
     */
    fun preferredCurrency(
        config: WallSelectionConfig,
        snapshot: WallBudgetSnapshot,
    ): WallCurrency? {
        return when (WallCurrencyPolicy.fromSelection(config)) {
            WallCurrencyPolicy.GOLD_ONLY -> WallCurrency.GOLD
            WallCurrencyPolicy.ELIXIR_ONLY -> WallCurrency.ELIXIR
            WallCurrencyPolicy.SMART_SELECTION -> {
                val g = snapshot.remainingGoldBudget ?: 0L
                val e = snapshot.remainingElixirBudget ?: 0L
                when {
                    snapshot.remainingGoldBudget == null && snapshot.remainingElixirBudget == null -> null
                    g > e && snapshot.remainingGoldBudget != null -> WallCurrency.GOLD
                    e > g && snapshot.remainingElixirBudget != null -> WallCurrency.ELIXIR
                    snapshot.remainingGoldBudget != null && snapshot.remainingElixirBudget == null -> WallCurrency.GOLD
                    snapshot.remainingElixirBudget != null && snapshot.remainingGoldBudget == null -> WallCurrency.ELIXIR
                    config.preferredCurrency == WallPreferredCurrency.GOLD_FIRST -> WallCurrency.GOLD
                    config.preferredCurrency == WallPreferredCurrency.ELIXIR_FIRST -> WallCurrency.ELIXIR
                    else -> null
                }
            }
        }
    }

    /**
     * Ranks identified candidates using [selectionConfig] and filters to those
     * strictly affordable under [snapshot], returning either the chosen candidate
     * or a clear refusal explanation naming the real budget/reserve/balance blocker.
     */
    fun selectNextUpgrade(
        candidates: List<WallCandidate>,
        selectionConfig: WallSelectionConfig,
        snapshot: WallBudgetSnapshot,
    ): Pair<WallCandidate?, String?> {
        if (!snapshot.canCompleteAnotherWall()) {
            return null to "max walls per run reached (${snapshot.policy.maxWallsPerRun})"
        }
        val preferred = preferredCurrency(selectionConfig, snapshot)
        val ranked = WallSelection.rank(candidates, selectionConfig, preferred)
        if (ranked.isEmpty()) {
            val anyIdentified = candidates.any { it.state == WallRowState.IDENTIFIED && it.price > 0L }
            return null to if (anyIdentified) {
                "no wall row matches ${snapshot.policy.currencyPolicy.label}"
            } else {
                "no identified wall row found"
            }
        }
        val firstAffordable = ranked.firstOrNull { canAfford(snapshot, it).allowed }
        if (firstAffordable != null) {
            return firstAffordable to null
        }
        val topReason = canAfford(snapshot, ranked.first()).reason ?: "budget or reserve limit reached"
        return null to topReason
    }

    private data class CurrencyBudgetFields(
        val balance: Long?,
        val state: BalanceState,
        val reserve: Long,
        val aboveReserve: Long?,
        val cap: Long?,
        val remainingBudget: Long?,
    )
}
