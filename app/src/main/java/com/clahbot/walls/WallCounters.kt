package com.clahbot.walls

import com.clahbot.ocr.NumberParser
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import com.clahbot.ocr.ResourceKind

/**
 * Finds the live gold and elixir counters in their dedicated top strip.
 *
 * A counter is accepted only when all three facts agree:
 *  - it is in the counter strip (top of the village/list screen);
 *  - its icon classifies as gold/elixir/dark (the caller supplies the sampler);
 *  - it sits in the left-most icon-classified numeric column. The build panel
 *    puts upgrade prices in a column to the right of the counters, so scanning
 *    every number in the strip in OCR order (the old behaviour) could pair a
 *    panel price with the gold icon and report 16,000,000 or 25,000,000.
 *
 * Two-digit noise (the 90 / 56 readings in the report) and any other
 * implausible value are rejected rather than shown. When the current frame has
 * no valid reading, the caller may pass the last [Reading] so the previous
 * value is kept with an explicit stale flag — never silently presented as live.
 */
object WallCounters {

    /**
     * Explicit per-currency resource OCR result with provenance, verification state,
     * region bounds and failure reason (Part E1).
     */
    data class ResourceReading(
        val currency: String,
        val parsedBalance: Long?,
        val rawOcrText: String?,
        val confidence: Float,
        val capturedAtMillis: Long,
        val regionBounds: OcrBox?,
        val verificationState: BalanceState,
        val failureReason: String? = null
    )

    data class Reading(
        val gold: Long? = null,
        val elixir: Long? = null,
        /** Numbers that looked like counters, whether or not an icon matched. */
        val rows: Int = 0,
        val classified: Int = 0,
        /** The gold value is carried over from an earlier frame. */
        val goldStale: Boolean = false,
        /** The elixir value is carried over from an earlier frame. */
        val elixirStale: Boolean = false,
        /** At least two captures of the unchanged screen agreed on gold. */
        val goldVerified: Boolean = false,
        /** At least two captures of the unchanged screen agreed on elixir. */
        val elixirVerified: Boolean = false,
        /** HUD counter numbers were read without a positively recognized icon for gold/elixir. */
        val currencyUnrecognized: Boolean = false,
        /** Structured diagnostics per currency for logging and UI explanation. */
        val goldDetail: ResourceReading? = null,
        val elixirDetail: ResourceReading? = null
    ) {
        val anything: Boolean get() = gold != null || elixir != null
        val stale: Boolean get() = goldStale || elixirStale

        /** Round 4.4 Stage 2: the honest state of the gold reading. */
        fun goldState(): BalanceState = state(gold, goldStale, goldVerified, currencyUnrecognized && rows > 0)

        /** Round 4.4 Stage 2: the honest state of the elixir reading. */
        fun elixirState(): BalanceState = state(elixir, elixirStale, elixirVerified, currencyUnrecognized && rows > 0)

        /** Why gold is in that state, for the panel and the log. */
        fun goldStateReason(): String =
            goldDetail?.failureReason?.takeIf { goldState() != BalanceState.READABLE_AND_VERIFIED }
                ?: stateReason("gold", gold, goldStale, goldVerified, currencyUnrecognized && rows > 0)

        /** Why elixir is in that state, for the panel and the log. */
        fun elixirStateReason(): String =
            elixirDetail?.failureReason?.takeIf { elixirState() != BalanceState.READABLE_AND_VERIFIED }
                ?: stateReason("elixir", elixir, elixirStale, elixirVerified, currencyUnrecognized && rows > 0)

        /** Status text for the Walls tab, so a bad read is visible, not silent. */
        fun describe(): String = when {
            gold != null && elixir != null && stale ->
                "gold ${compact(gold)}${staleMark(goldStale)} · " +
                    "elixir ${compact(elixir)}${staleMark(elixirStale)}"
            gold != null && elixir != null -> "gold ${compact(gold)} · elixir ${compact(elixir)}"
            gold != null -> "gold ${compact(gold)}${staleMark(goldStale)} · elixir not read"
            elixir != null ->
                "elixir ${compact(elixir)}${staleMark(elixirStale)} · gold not read"
            rows > 0 -> "counters unreadable"
            else -> "no counters on screen"
        }

        private fun state(
            value: Long?,
            stale: Boolean,
            verified: Boolean,
            currencyUnknown: Boolean = false
        ): BalanceState = when {
            value == null && currencyUnknown -> BalanceState.CURRENCY_UNKNOWN
            value == null -> BalanceState.UNREADABLE
            stale -> BalanceState.STALE
            verified -> BalanceState.READABLE_AND_VERIFIED
            else -> BalanceState.READABLE_BUT_UNVERIFIED
        }

        private fun stateReason(
            label: String,
            value: Long?,
            stale: Boolean,
            verified: Boolean,
            currencyUnknown: Boolean = false
        ): String = when (state(value, stale, verified, currencyUnknown)) {
            BalanceState.UNREADABLE -> "$label counter unreadable on this frame"
            BalanceState.STALE ->
                "$label ${format(value)} is stale from an earlier frame - not live"
            BalanceState.READABLE_AND_VERIFIED ->
                "$label ${format(value)} verified across at least two captures"
            BalanceState.READABLE_BUT_UNVERIFIED ->
                "$label ${format(value)} read once - not independently verified"
            BalanceState.CURRENCY_UNKNOWN ->
                "$label counter digits seen but currency icon could not be verified"
        }

        private fun format(value: Long?): String =
            value?.let { String.format(java.util.Locale.US, "%,d", it) } ?: "not read"

        private fun staleMark(isStale: Boolean) = if (isStale) " (stale)" else ""

        private fun compact(value: Long): String = when {
            value >= 1_000_000L -> "${value / 1_000_000}M"
            value >= 1_000L -> "${value / 1_000}K"
            else -> value.toString()
        }
    }

    /**
     * Reads the counters of one frame.
     *
     * @param previous the last valid reading, used only to keep a previously
     *   read value with its stale flag when this frame cannot read that
     *   resource. Never upgrades a stale value to a live one.
     */
    @JvmOverloads
    fun read(
        lines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int,
        classify: (OcrBox) -> ResourceKind?,
        previous: Reading? = null,
        capturedAtMillis: Long = 0L
    ): Reading {
        if (frameWidth <= 0 || frameHeight <= 0) return Reading()
        val candidates = ArrayList<Candidate>()
        for (line in lines) {
            val box = line.box ?: continue
            if (box.centerY > frameHeight * TOP_LIMIT) continue
            if (box.centerX < frameWidth * LEFT_LIMIT) continue
            val value = NumberParser.parseBalance(line.text) ?: continue
            candidates += Candidate(box, value, line.text, classify(box))
        }
        if (candidates.isEmpty()) return carry(Reading(), previous, capturedAtMillis)

        val column = leftMostIconColumn(candidates, frameWidth)
        val byKind = column
            .filter { it.value in MIN_PLAUSIBLE..MAX_PLAUSIBLE }
            .groupBy { it.kind }
        val goldCandidate = byKind[ResourceKind.GOLD]?.minByOrNull { it.box.centerY }
        val elixirCandidate = byKind[ResourceKind.ELIXIR]?.minByOrNull { it.box.centerY }
        val classifiedCount = column.count { it.kind == ResourceKind.GOLD || it.kind == ResourceKind.ELIXIR }
        val rawFallback = candidates.filter { it.value in MIN_PLAUSIBLE..MAX_PLAUSIBLE }
            .joinToString(", ") { it.rawText.trim() }
            .takeIf { it.isNotBlank() }
        val currencyUnknown = candidates.any { it.value in MIN_PLAUSIBLE..MAX_PLAUSIBLE } && column.isEmpty()

        val goldDetail = ResourceReading(
            currency = "gold",
            parsedBalance = goldCandidate?.value,
            rawOcrText = goldCandidate?.rawText ?: rawFallback,
            confidence = if (goldCandidate != null) 0.7f else 0f,
            capturedAtMillis = capturedAtMillis,
            regionBounds = goldCandidate?.box,
            verificationState = when {
                goldCandidate != null -> BalanceState.READABLE_BUT_UNVERIFIED
                currencyUnknown -> BalanceState.CURRENCY_UNKNOWN
                else -> BalanceState.UNREADABLE
            },
            failureReason = when {
                goldCandidate != null -> null
                currencyUnknown -> "gold counter icon currency unrecognized or ambiguous"
                else -> "gold counter unreadable on this frame"
            }
        )
        val elixirDetail = ResourceReading(
            currency = "elixir",
            parsedBalance = elixirCandidate?.value,
            rawOcrText = elixirCandidate?.rawText ?: rawFallback,
            confidence = if (elixirCandidate != null) 0.7f else 0f,
            capturedAtMillis = capturedAtMillis,
            regionBounds = elixirCandidate?.box,
            verificationState = when {
                elixirCandidate != null -> BalanceState.READABLE_BUT_UNVERIFIED
                currencyUnknown -> BalanceState.CURRENCY_UNKNOWN
                else -> BalanceState.UNREADABLE
            },
            failureReason = when {
                elixirCandidate != null -> null
                currencyUnknown -> "elixir counter icon currency unrecognized or ambiguous"
                else -> "elixir counter unreadable on this frame"
            }
        )
        val current = Reading(
            gold = goldCandidate?.value,
            elixir = elixirCandidate?.value,
            rows = candidates.size,
            classified = classifiedCount,
            currencyUnrecognized = currencyUnknown,
            goldDetail = goldDetail,
            elixirDetail = elixirDetail
        )
        return carry(current, previous, capturedAtMillis)
    }

    /**
     * Folds several readings of the SAME unchanged screen into one answer.
     *
     * A single capture can mis-read a counter (a flying banner, a gem icon over a
     * digit), so a value is accepted only when at least two of the samples agree.
     * One lonely reading is not an agreement: the currency is left unread (and
     * may still be carried forward with its stale marker by [carry]).
     *
     * Builders use the same 2-of-3 rule in [BuilderDetection.majority]; this is
     * the balance counterpart so both halves of the report are equally strict.
     */
    fun agree(readings: List<Reading>, previous: Reading? = null): Reading {
        if (readings.isEmpty()) return carry(Reading(), previous)
        if (readings.size == 1) return carry(readings.single(), previous)
        val gold = agreeValue(readings) { it.gold }
        val elixir = agreeValue(readings) { it.elixir }
        val agreedGoldDetail = readings.firstOrNull { it.gold == gold }?.goldDetail
        val agreedElixirDetail = readings.firstOrNull { it.elixir == elixir }?.elixirDetail
        val anyUnrecognized = readings.any { it.currencyUnrecognized }
        val maxTs = readings.mapNotNull { it.goldDetail?.capturedAtMillis ?: it.elixirDetail?.capturedAtMillis }.maxOrNull() ?: 0L

        fun buildAgreedDetail(
            currency: String,
            agreedVal: Long?,
            matched: ResourceReading?,
            allRaw: List<String>,
            allVals: List<Long>
        ): ResourceReading {
            val state = when {
                agreedVal != null -> BalanceState.READABLE_AND_VERIFIED
                anyUnrecognized && allVals.isEmpty() -> BalanceState.CURRENCY_UNKNOWN
                else -> BalanceState.UNREADABLE
            }
            val reason = when (state) {
                BalanceState.READABLE_AND_VERIFIED -> null
                BalanceState.CURRENCY_UNKNOWN -> "$currency currency icon unrecognized across ${readings.size} samples"
                else -> if (allVals.isNotEmpty()) {
                    "$currency samples disagreed (${allVals.joinToString(" vs ")})"
                } else {
                    "$currency counter unreadable across ${readings.size} samples"
                }
            }
            return ResourceReading(
                currency = currency,
                parsedBalance = agreedVal,
                rawOcrText = matched?.rawOcrText ?: allRaw.distinct().takeIf { it.isNotEmpty() }?.joinToString(" | "),
                confidence = if (agreedVal != null) 0.95f else 0f,
                capturedAtMillis = matched?.capturedAtMillis ?: maxTs,
                regionBounds = matched?.regionBounds,
                verificationState = state,
                failureReason = reason
            )
        }

        val goldDetail = buildAgreedDetail(
            "gold",
            gold,
            agreedGoldDetail,
            readings.mapNotNull { it.goldDetail?.rawOcrText },
            readings.mapNotNull { it.gold }
        )
        val elixirDetail = buildAgreedDetail(
            "elixir",
            elixir,
            agreedElixirDetail,
            readings.mapNotNull { it.elixirDetail?.rawOcrText },
            readings.mapNotNull { it.elixir }
        )
        val current = Reading(
            gold = gold,
            elixir = elixir,
            rows = readings.maxOfOrNull { it.rows } ?: 0,
            classified = readings.maxOfOrNull { it.classified } ?: 0,
            // agreeValue only returns a value at least two captures shared.
            goldVerified = gold != null,
            elixirVerified = elixir != null,
            currencyUnrecognized = anyUnrecognized && gold == null && elixir == null,
            goldDetail = goldDetail,
            elixirDetail = elixirDetail
        )
        return carry(current, previous, maxTs)
    }

    /** The value at least two samples share, or null when no value does. */
    private fun agreeValue(readings: List<Reading>, pick: (Reading) -> Long?): Long? =
        readings.mapNotNull(pick)
            .groupingBy { it }
            .eachCount()
            .entries
            .filter { it.value >= 2 }
            .maxByOrNull { it.value }
            ?.key

    /**
     * The numeric column that actually carries a resource icon, choosing the
     * left-most such column. Panel prices are further right and are therefore
     * excluded. Unclassified numbers do not create a column of their own.
     */
    private fun leftMostIconColumn(
        candidates: List<Candidate>,
        frameWidth: Int
    ): List<Candidate> {
        val classified = candidates.filter { it.kind != null }
        if (classified.isEmpty()) return emptyList()
        val sorted = classified.sortedBy { it.box.centerX }
        val columns = ArrayList<MutableList<Candidate>>()
        var column = ArrayList<Candidate>()
        var anchor = sorted.first().box.centerX
        for (candidate in sorted) {
            if (candidate.box.centerX - anchor > frameWidth * COLUMN_GAP) {
                if (column.isNotEmpty()) columns += column
                column = ArrayList()
                anchor = candidate.box.centerX
            }
            column += candidate
        }
        if (column.isNotEmpty()) columns += column
        return columns.firstOrNull().orEmpty()
    }

    /** Keeps a previous value only with a stale marker; never invents one. */
    private fun carry(current: Reading, previous: Reading?, capturedAtMillis: Long = 0L): Reading {
        if (previous == null) return current
        val gold = current.gold ?: previous.gold?.takeIf { it in MIN_PLAUSIBLE..MAX_PLAUSIBLE }
        val elixir = current.elixir ?: previous.elixir?.takeIf { it in MIN_PLAUSIBLE..MAX_PLAUSIBLE }
        val goldStale = current.gold == null && gold != null
        val elixirStale = current.elixir == null && elixir != null
        val goldDetail = if (goldStale) {
            ResourceReading(
                currency = "gold",
                parsedBalance = gold,
                rawOcrText = previous.goldDetail?.rawOcrText,
                confidence = 0f,
                capturedAtMillis = previous.goldDetail?.capturedAtMillis ?: capturedAtMillis,
                regionBounds = previous.goldDetail?.regionBounds,
                verificationState = BalanceState.STALE,
                failureReason = "gold value carried over from an earlier frame - stale"
            )
        } else {
            current.goldDetail
        }
        val elixirDetail = if (elixirStale) {
            ResourceReading(
                currency = "elixir",
                parsedBalance = elixir,
                rawOcrText = previous.elixirDetail?.rawOcrText,
                confidence = 0f,
                capturedAtMillis = previous.elixirDetail?.capturedAtMillis ?: capturedAtMillis,
                regionBounds = previous.elixirDetail?.regionBounds,
                verificationState = BalanceState.STALE,
                failureReason = "elixir value carried over from an earlier frame - stale"
            )
        } else {
            current.elixirDetail
        }
        return current.copy(
            gold = gold,
            elixir = elixir,
            goldStale = goldStale,
            elixirStale = elixirStale,
            goldVerified = current.goldVerified,
            elixirVerified = current.elixirVerified,
            goldDetail = goldDetail,
            elixirDetail = elixirDetail
        )
    }

    private class Candidate(val box: OcrBox, val value: Long, val rawText: String, val kind: ResourceKind?)

    /** Public share of frame height covering the top resource HUD. */
    const val TOP_LIMIT_FRACTION = 0.26f

    /** The counter strip lives in the top quarter of the village. */
    private const val TOP_LIMIT = TOP_LIMIT_FRACTION

    /**
     * 40 % rather than the old 58 %: with the build panel open the gold number
     * starts around 52 % of the width, and its digits begin further left.
     */
    private const val LEFT_LIMIT = 0.40f

    /** A different column starts when the gap exceeds this fraction of width. */
    private const val COLUMN_GAP = 0.08f

    /**
     * Clash counters are always at least three digits on a real village; the
     * 90 / 56 readings in the bug report are OCR noise, not balances.
     */
    const val MIN_PLAUSIBLE = 100L

    /** A single counter can never exceed this; larger reads are OCR garbage. */
    const val MAX_PLAUSIBLE = 999_999_999L
}
