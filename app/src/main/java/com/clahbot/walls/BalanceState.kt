package com.clahbot.walls

/**
 * Round 4.4 Stage 2: the honest state of one resource reading.
 *
 * A balance is only usable for authorization when it is
 * [READABLE_AND_VERIFIED]. The other states are deliberately distinct so the
 * panel can say why it will not act:
 *
 *  - [READABLE_AND_VERIFIED] — at least two captures of the unchanged screen
 *    agreed on the value;
 *  - [READABLE_BUT_UNVERIFIED] — one capture saw a plausible value but no
 *    second capture confirmed it; never treated as authorization;
 *  - [STALE] — the value was carried forward from an earlier frame because the
 *    current frame could not read it; never treated as live;
 *  - [UNREADABLE] — no plausible value was read at all;
 *  - [CURRENCY_UNKNOWN] — a price's resource icon could not be classified, so
 *    no balance can be matched to it.
 */
enum class BalanceState(val label: String) {
    READABLE_AND_VERIFIED("readable and verified"),
    READABLE_BUT_UNVERIFIED("readable but unverified"),
    STALE("stale"),
    UNREADABLE("unreadable"),
    CURRENCY_UNKNOWN("currency unknown");

    /** True only for a live, independently confirmed reading. */
    val authorizes: Boolean get() = this == READABLE_AND_VERIFIED
}
