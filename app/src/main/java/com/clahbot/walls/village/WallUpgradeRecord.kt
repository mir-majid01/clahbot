package com.clahbot.walls.village

import com.google.gson.annotations.SerializedName

/**
 * One recorded wall-upgrade outcome for a profile's history.
 *
 * [fromLevel] is the level of the piece that was upgraded (target level is
 * `fromLevel + 1` under the game's upgrade model). [verification] is a
 * short verdict string produced by `UpgradeVerification` (`VERIFIED: …` /
 * `UNVERIFIED: …`); the [VERIFIED_PREFIX] contract is what separates
 * progress-advancing records from merely-recorded ones.
 */
data class WallUpgradeRecord(
    /** Wall level of the piece before the upgrade. */
    val fromLevel: Int,
    /** Piece cost as shown/validated on the confirmation dialog. */
    val cost: Long,
    /** Gold ("gold") or elixir ("elixir"); dark elixir is never a wall cost. */
    val currency: String,
    /** Wall-clock time of the attempt. */
    val atMillis: Long,
    /**
     * Verdict from `UpgradeVerification`: `"verified: <detail>"` or
     * `"unverified: <reason>"`. Never empty.
     */
    val verification: String,
    /** True when the attempt was allowed to tap; false for dry-run records. */
    val executed: Boolean,
) {
    init {
        require(verification.isNotBlank()) { "verification verdict must not be blank" }
        require(currency == "gold" || currency == "elixir") { "unsupported wall currency: $currency" }
    }

    val isVerified: Boolean get() = verification.startsWith(VERIFIED_PREFIX)

    companion object {
        /** Must match the prefix `UpgradeVerification.Verified` renders. */
        const val VERIFIED_PREFIX = "verified:"
    }
}

/**
 * Per-profile wall progress derived only from [WallUpgradeRecord]s whose
 * verdict starts with [WallUpgradeRecord.VERIFIED_PREFIX]. Unverified
 * attempts never advance these counters — the inventory must not be trusted
 * to have changed.
 *
 * [uncertain] is the stale-JSON / live-discrepancy flag: when reconciliation
 * disagrees with the imported inventory, progress display must be marked as
 * uncertain instead of silently trusting either side.
 */
data class WallProgress(
    /** Wall level → number of pieces verified upgraded FROM that level. */
    @SerializedName("verifiedUpgrades") val verifiedUpgrades: Map<Int, Int> = emptyMap(),
    val lastVerifiedAtMillis: Long = 0L,
    val uncertain: Boolean = false,
) {
    val totalVerifiedUpgrades: Int get() = verifiedUpgrades.values.sum()
}
