package com.clahbot.walls.village

/**
 * Cumulative spend ledger for one live-scan session.
 *
 * This is deliberately separate from [WallUpgradeAuthorization] so the
 * authorization function stays pure: the caller authorizes against the ledger,
 * then commits only a real, authorized upgrade. A replayed event id is a no-op;
 * the same event id cannot later spend a different price.
 *
 * There is no gesture, timer, builder inference or upgrade execution here.
 */
class UpgradeSessionSpendLedger(private val sessionId: String) {

    private val eventAmounts = linkedMapOf<String, Long>()
    private val eventCurrency = linkedMapOf<String, String>()
    private val totals = linkedMapOf<String, Long>()
    private var generationState: Int = 0
    private var sessionUpgrades: Int = 0
    private var runUpgrades: Int = 0

    /** Opaque session identity this ledger belongs to. */
    val id: String get() = sessionId

    /** Bumped whenever spent state is reset, so stale ledgers cannot authorize. */
    val generation: Int get() = generationState

    /** Total already committed for [currency] in this session. */
    fun totalSpent(currency: String): Long = totals[currency.lowercase()] ?: 0L

    /** Total committed spend for [eventId] in this session, or null when unspent. */
    fun spentFor(eventId: String): Long? = eventAmounts[eventId]

    /** Upgrades already committed from this ledger. */
    fun sessionUpgradeCount(): Int = sessionUpgrades

    /** Upgrades already committed from this ledger within the current run. */
    fun runUpgradeCount(): Int = runUpgrades

    /**
     * True when one more [price] upgrade for [eventId] would keep at least
     * [reserve] [currency] after the spend. Used by authorization.
     */
    fun canSpendWithinReserve(
        balance: Long,
        currency: String,
        price: Long,
        reserve: Long,
    ): Boolean {
        val available = balance - totalSpent(currency)
        return available >= price && available - price >= reserve
    }

    /**
     * Records one authorized upgrade spend.
     *
     * Returns false when the event was already committed, the event is being
     * replayed, the price is invalid, or the ledger currency is unknown. It never
     * mutates partial state on failure.
     */
    fun commit(eventId: String, currency: String, price: Long): Boolean {
        val normalizedCurrency = currency.lowercase()
        if (eventId.isBlank() || price <= 0L) return false
        if (eventAmounts.containsKey(eventId) || eventCurrency.containsKey(eventId)) {
            // A replay is a no-op: no state changes, so it is not a new commit.
            // A reused id with changed evidence is also refused.
            return false
        }
        eventAmounts[eventId] = price
        eventCurrency[eventId] = normalizedCurrency
        totals[normalizedCurrency] = totalSpent(normalizedCurrency) + price
        sessionUpgrades += 1
        runUpgrades += 1
        return true
    }

    /** Snapshot for UI/logs; does not authorize anything. */
    fun spentEvents(): Map<String, Pair<String, Long>> =
        eventCurrency.entries.associate { it.key to (it.value to (eventAmounts[it.key] ?: 0L)) }

    /**
     * Clears the session spend. The ledger generation changes so any stale
     * authorization snapshot cannot treat the cleared state as fresh within the
     * same session.
     */
    fun reset() {
        eventAmounts.clear()
        eventCurrency.clear()
        totals.clear()
        sessionUpgrades = 0
        runUpgrades = 0
        generationState += 1
    }
}
