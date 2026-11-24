package com.clahbot.walls

import java.util.Locale

/** Why a physical row is being followed. */
enum class TargetMode {
    /** The user picked one row/level before the scan started. */
    EXPLICIT,

    /** The global priority plan picked the row after a complete scan. */
    PRIORITY,
}

/** Where target following stands. */
enum class TargetFollowStatus {
    SEARCHING,
    FOUND,
    AMBIGUOUS,
    IDENTITY_CHANGED,
    LOST,
    NOT_FOUND,
    UNREADABLE,
}

/**
 * The strongest identity evidence available for one physical wall row.
 *
 * A wall row has no permanent id in the game UI. What exists is a group label:
 * level badge, `Wall x N` count, price and payment currency. Level alone is NOT
 * unique evidence (the list can hold several rows at one level after an OCR
 * split or a list re-render), so a spec with only a level never claims a
 * confident identity; the optional fields tighten the match.
 *
 * [listIndex] is deliberately absent: a list index is viewport-local positional
 * evidence, not identity, and it is attached only to a concrete observation.
 */
data class WallTargetSpec(
    val mode: TargetMode,
    val level: Int,
    val count: Int? = null,
    val price: Long? = null,
    val currency: String? = null,
    val title: String? = null,
) {
    init {
        require(level > 0) { "a target needs a readable wall level" }
    }

    /** True when more than the level narrows the row down. */
    val hasStrongIdentity: Boolean
        get() = count != null || price != null || currency != null || title != null

    /** Compact label for the controller/dashboard. */
    val label: String
        get() = buildString {
            append("L").append(level)
            count?.let { append(" x").append(it) }
            price?.let { append(" ").append(AutoWallsScan.priceLabel(it)) }
            currency?.let { append(" ").append(it) }
        }

    /** True when [row] carries every piece of identity this spec knows. */
    fun matches(row: WallCandidate): Boolean {
        if (row.state != WallRowState.IDENTIFIED) return false
        if (row.level != level) return false
        if (count != null && row.count != count) return false
        if (price != null && row.price != price) return false
        if (currency != null && !row.currency.equals(currency, ignoreCase = true)) return false
        if (title != null && normalize(row.title) != normalize(title)) return false
        return true
    }

    /** Same level but contradicting identity: the row changed, not "absent". */
    fun contradicts(row: WallCandidate): Boolean {
        if (row.level != level || row.state != WallRowState.IDENTIFIED) return false
        if (count != null && row.count != null && row.count != count) return true
        if (price != null && row.price > 0L && row.price != price) return true
        return currency != null &&
            row.currency.isNotBlank() &&
            row.currency != "unknown" &&
            !row.currency.equals(currency, ignoreCase = true)
    }

    private fun normalize(value: String?): String =
        value.orEmpty().lowercase(Locale.US).replace('×', 'x').filter { it.isLetterOrDigit() }
}

/** One evidence-based target-following outcome, published for diagnostics. */
data class TargetFollowReport(
    val mode: TargetMode,
    val status: TargetFollowStatus,
    val level: Int,
    val count: Int? = null,
    val price: Long? = null,
    val currency: String? = null,
    /** Identity of the matched row, when one was found. */
    val rowId: String? = null,
    /** OCR confidence of the matched row's identity, when found. */
    val confidence: Float = 0f,
    /** Viewport ordinal (1-based) where the evidence was read. */
    val viewport: Int = 0,
    /** Viewport-local list position and full frame signature used for re-checks. */
    val listIndex: Int? = null,
    val rowKeys: List<String> = emptyList(),
    /** Vertical band of the matched title on the discovery frame. */
    val anchorBand: Int? = null,
    /** True when the traversal stopped before the bottom because the row was found. */
    val stoppedEarly: Boolean = false,
    val detail: String = "",
) {
    val found: Boolean get() = status == TargetFollowStatus.FOUND
    val refusal: String? get() = if (found) null else detail
}

/** What the scanner should do after reading one viewport. */
sealed interface TargetDecision {
    data object Continue : TargetDecision
    data class Stop(val report: TargetFollowReport) : TargetDecision
    data class Abort(val report: TargetFollowReport) : TargetDecision
}

/**
 * Evidence-based tracking of one planned wall row while the list is traversed.
 *
 * The tracker never uses elapsed time, list position or "the list probably went
 * far enough" as proof. Each viewport either contains exactly one row matching
 * the spec (stop), several (ambiguous: refuse), a same-level row whose known
 * identity contradicts the spec (identity changed: refuse), or a readable
 * frame without it (keep scrolling). An unreadable frame is not proof that the
 * target was passed: it leaves the tracker SEARCHING.
 *
 * [lost] is only meaningful for a confirmation recapture: once a row was seen,
 * a later readable frame that no longer contains it means the list moved out
 * from under the evidence, and the tracker refuses instead of guessing.
 *
 * JVM-pure: no device, no gesture, no OCR.
 */
class WallTargetTracking(val spec: WallTargetSpec) {

    var status: TargetFollowStatus = TargetFollowStatus.SEARCHING
        private set
    private var seenViewport: Int? = null
    private var seenRow: WallCandidate? = null
    private var seenKeys: List<String> = emptyList()
    private var seenBand: Int? = null
    private var lastDetail: String = "searching"

    /**
     * Feeds one viewport's rows.
     *
     * @param readable false when the capture proved nothing (no rows and no
     *   list evidence). Such a frame is never treated as "the target is gone".
     * @param moved true when the previous swipe provably moved the list.
     * @param bottom true only when the traversal proved the list's bottom.
     */
    fun observe(
        rows: List<WallCandidate>,
        viewport: Int,
        readable: Boolean,
        moved: Boolean,
        bottom: Boolean,
        anchorBand: Int? = null,
    ): TargetDecision {
        if (!readable) {
            status = TargetFollowStatus.UNREADABLE
            lastDetail = "viewport $viewport proved nothing; the target is not assumed passed"
            return TargetDecision.Continue
        }

        val matches = rows.filter(spec::matches)
        if (matches.size > 1) {
            status = TargetFollowStatus.AMBIGUOUS
            lastDetail = "${matches.size} rows match ${spec.label} on viewport $viewport; refusing to pick one"
            return TargetDecision.Abort(report(viewport, stoppedEarly = false))
        }
        if (matches.size == 1) {
            val row = matches.single()
            if (seenRow != null && seenViewport != viewport && moved) {
                // The same identity appeared on another viewport after a real
                // scroll: repeated rows mean the positional evidence is not
                // trustworthy, so the target is ambiguous rather than found.
                status = TargetFollowStatus.AMBIGUOUS
                lastDetail = "${spec.label} was seen on viewports $seenViewport and $viewport; " +
                    "duplicate rows make the physical target ambiguous"
                return TargetDecision.Abort(report(viewport, stoppedEarly = false))
            }
            status = TargetFollowStatus.FOUND
            seenViewport = viewport
            seenRow = row
            seenKeys = viewportKeys(rows)
            seenBand = anchorBand
            lastDetail = "found ${row.title ?: "Wall"} at viewport $viewport position ${row.listIndex}"
            return TargetDecision.Stop(report(viewport, stoppedEarly = true))
        }

        // A row at the expected level whose known identity contradicts the spec
        // is a changed target, not a missing one.
        if (spec.hasStrongIdentity) {
            val contradiction = rows.firstOrNull { spec.contradicts(it) }
            if (contradiction != null) {
                status = TargetFollowStatus.IDENTITY_CHANGED
                lastDetail = "level ${spec.level} row changed identity " +
                    "(x${contradiction.count ?: "?"} ${contradiction.price} ${contradiction.currency}) " +
                    "on viewport $viewport; expected ${spec.label}"
                return TargetDecision.Abort(report(viewport, stoppedEarly = false))
            }
        }

        if (seenRow != null) {
            status = TargetFollowStatus.LOST
            lastDetail = "${spec.label} was seen at viewport $seenViewport but is absent from " +
                "readable viewport $viewport; the list moved out from under the evidence"
            return TargetDecision.Abort(report(viewport, stoppedEarly = false))
        }
        if (bottom) {
            status = TargetFollowStatus.NOT_FOUND
            lastDetail = "the list reached its bottom without a row matching ${spec.label}"
            return TargetDecision.Abort(report(viewport, stoppedEarly = false))
        }
        status = TargetFollowStatus.SEARCHING
        lastDetail = "no row matching ${spec.label} on viewport $viewport"
        return TargetDecision.Continue
    }

    /** Ends the traversal without a match (bottom, cap, abort, unreadable). */
    fun end(viewport: Int, reason: String, unreadable: Boolean = false): TargetFollowReport {
        status = if (unreadable) TargetFollowStatus.UNREADABLE else TargetFollowStatus.NOT_FOUND
        lastDetail = reason
        return report(viewport, stoppedEarly = false)
    }

    private fun report(viewport: Int, stoppedEarly: Boolean) = TargetFollowReport(
        mode = spec.mode,
        status = status,
        level = spec.level,
        count = seenRow?.count ?: spec.count,
        price = seenRow?.price?.takeIf { it > 0L } ?: spec.price,
        currency = seenRow?.currency?.takeIf { it == "gold" || it == "elixir" } ?: spec.currency,
        rowId = seenRow?.id,
        confidence = seenRow?.confidence ?: 0f,
        viewport = viewport,
        listIndex = seenRow?.listIndex,
        rowKeys = seenKeys,
        anchorBand = seenBand,
        stoppedEarly = stoppedEarly,
        detail = lastDetail,
    )

    private fun viewportKeys(rows: List<WallCandidate>): List<String> =
        rows.sortedBy { it.listIndex }.map { it.id }
}