package com.clahbot.walls

import java.util.Locale

/** How completely and honestly a scan concluded. */
enum class ScanOutcome {
    /** At least one wall row was discovered across the captured viewports. */
    ROWS_DETECTED,
    /** The scan provably reached the bottom and found zero wall rows. */
    VERIFIED_EMPTY,
    /** Wall-like rows were found but none reached IDENTIFIED state. */
    WALL_LIKE_UNCERTAIN,
    /** One or more viewports were unreadable and the bottom was not proven. */
    UNREADABLE,
    /** Rows were found but the scan ended before proving the bottom. */
    PARTIAL_SCAN,
    /** The scan was aborted due to a screen-state change. */
    SCREEN_ABORT,
    /** The scan ended without confirming the bottom. */
    BOTTOM_UNCONFIRMED,
}

/**
 * One read-only scan of the wall list (Auto Walls 2.0 Phase 1 UI). It records
 * what the real pipeline found on the captured frame, what the user's selection
 * settings would choose, and whether tapping stayed locked. It carries no
 * gesture and is never an execution record.
 */
data class AutoWallsScanReport(
    val at: Long,
    val foregroundPackage: String? = null,
    val gameForeground: Boolean = false,
    val captured: Boolean = false,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val lineCount: Int = 0,
    val screenState: String = "",
    val screenConfidence: Float = 0f,
    /** Every wall row discovered on the frame, in list order. */
    val candidates: List<WallCandidate> = emptyList(),
    /** Rows that pass Pay with + min confidence, ranked by the strategy. */
    val eligible: List<WallCandidate> = emptyList(),
    val selected: WallCandidate? = null,
    /** Exact reason nothing was selected, or null when [selected] is set. */
    val reason: String? = null,
    val strategy: WallSelectionStrategy = WallSelectionStrategy.CHEAPEST_FIRST,
    val currency: WallCurrency = WallCurrency.BOTH,
    val minConfidence: Float = 0.6f,
    /**
     * Round 4.4 Stage 6: the configured currency preference.
     */
    val preferredCurrency: WallPreferredCurrency = WallPreferredCurrency.BOTH_AUTOMATIC,
    /** Round 4.4 Stage 6: whether the automatic currency choice is enabled. */
    val smartCurrency: Boolean = false,
    /**
     * Round 4.4 Stage 6: the currency the strategy chose for this scan, or
     * null when nothing could be decided. It is an ordering preference only —
     * it never says that a spend is allowed.
     */
    val currencyPreference: WallCurrency? = null,
    /** Round 4.4 Stage 6: why that currency was chosen. */
    val currencyReason: String = "",
    val allowTapping: Boolean = false,
    /** Live gold/elixir counter readings, or null when the strip was unreadable. */
    val goldBalance: Long? = null,
    val elixirBalance: Long? = null,
    /** The balance above is carried over from an earlier frame and is not live. */
    val goldStale: Boolean = false,
    val elixirStale: Boolean = false,
    /**
     * Round 4.4 Stage 2: how the gold/elixir reading was obtained. Only
     * [BalanceState.READABLE_AND_VERIFIED] may authorize spending; the other
     * states are shown verbatim so the panel never hides a bad read.
     */
    val goldState: BalanceState = BalanceState.UNREADABLE,
    val elixirState: BalanceState = BalanceState.UNREADABLE,
    val goldStateReason: String = "",
    val elixirStateReason: String = "",
    /** How many viewports the controlled top-to-bottom scan captured. */
    val viewports: Int = 0,
    /** True when the scan reached the end of the list (a viewport added nothing). */
    val bottomReached: Boolean = false,
    /** Why the scan loop stopped early, or null when it reached the bottom. */
    val scanNote: String? = null,
    val builderDetected: Boolean = false,
    val builderStatus: String = "",
    val builderFree: Int? = null,
    val builderTotal: Int? = null,
    val builderBusy: Int? = null,
    val builderGoblinOffer: Boolean = false,
    /** True when the scan actually answered the Goblin-offer question. */
    val builderGoblinKnown: Boolean = false,
    /**
     * Builder's Apprentice was seen. Kept separate from the regular builder
     * count and from the Goblin Builder: it is a helper, never a free regular
     * builder, and it is never inferred from the Goblin keyword.
     */
    val builderApprentice: Boolean = false,
    /** BOB was seen; also separate from both regular builders and the Goblin. */
    val builderBob: Boolean = false,
    val builderConfidence: Float = 0f,
    /**
     * Where the builder reading came from: `live`, `retained` (the last
     * validated reading, carried forward because this scan had no new
     * evidence) or `none`. Scrolling never replaces a validated count with
     * "uncertain"; it retains the count and labels its age instead.
     */
    val builderEvidence: String = "",
    /** Age of a retained builder reading, e.g. "12s ago"; empty when live. */
    val builderAge: String = "",
    /**
     * Affordability of [selected] against the live balances. Detection,
     * planner selection and affordability are three separate facts: a row can
     * be detected and selected while the account cannot pay for it.
     * `null` means the balance or price was unreadable — unknown, never zero.
     */
    val selectedAffordable: Boolean? = null,
    /** One-line affordability explanation for [selected]. */
    val selectedAffordability: String = "",
    /**
     * Id of the scan that produced this report (Round 3.5 conflict C8).
     * A persisted report can only be tied to the session that produced it
     * through this id; 0 marks reports built outside a gate-owning scan.
     */
    val scanId: Long = 0L,
    /**
     * Player tag of the profile that was active when the scan ran, or null when
     * no profile was selected / the report predates identity tracking.
     *
     * A scan without a matching identity must never be applied to another
     * account's inventory. This is a label only: it grants no authorization.
     */
    val profileTag: String? = null,
    /**
     * Target-following evidence for this traversal, when a target was tracked.
     * Null means this was an ordinary top-to-bottom scan.
     */
    val target: TargetFollowReport? = null,
    /** How completely and honestly the scan concluded. */
    val outcome: ScanOutcome = ScanOutcome.BOTTOM_UNCONFIRMED,
) {
    val readableRows: Int
        get() = candidates.count { it.level > 0 && it.price > 0L && it.currency != "unknown" }

    /** Rows whose title, level, price and currency were all read. */
    val identifiedRows: Int
        get() = candidates.count { it.state == WallRowState.IDENTIFIED }

    /** Wall rows that were read but whose price or currency is missing. */
    val partialRows: Int
        get() = candidates.count { it.state == WallRowState.PARTIAL }

    /** Wall rows whose level or price stayed ambiguous. */
    val uncertainRows: Int
        get() = candidates.count { it.state == WallRowState.UNCERTAIN }

    /** Walls the gold balance could pay for across the discovered gold rows. */
    val affordableGold: Long?
        get() = AutoWallsScan.affordableWalls(
            candidates.filter { it.currency == "gold" }, goldBalance
        )

    /** Walls the elixir balance could pay for across the discovered elixir rows. */
    val affordableElixir: Long?
        get() = AutoWallsScan.affordableWalls(
            candidates.filter { it.currency == "elixir" }, elixirBalance
        )
}

/**
 * Builds [AutoWallsScanReport]s from captured frames. Pure: it only replays
 * lines through [WallDiscovery] and [WallSelection], so a scan cannot tap,
 * scroll or start the machine — there is no device here at all.
 */
object AutoWallsScan {

    const val GAME_PACKAGE = "com.supercell.clashofclans"

    fun isGameForeground(pkg: String?): Boolean = pkg == GAME_PACKAGE

    fun analyze(
        frame: WallFrame,
        config: AutoWallsConfig,
        at: Long = System.currentTimeMillis(),
        reserves: WallTriggerConfig = WallTriggerConfig(),
        goldCapacity: Long? = null,
        elixirCapacity: Long? = null
    ): AutoWallsScanReport = analyzeScan(
        rows = frame.candidates(),
        frame = frame,
        config = config,
        counters = frame.counters(),
        builder = BuilderDetection.detect(
            frame.lines,
            frame.width,
            frame.height,
            frame.builderFaceAt
        ),
        viewports = 1,
        bottomReached = false,
        scanNote = null,
        at = at,
        reserves = reserves,
        goldCapacity = goldCapacity,
        elixirCapacity = elixirCapacity
    )

    /**
     * Builds the report for a controlled top-to-bottom scan: [rows] are the
     * merged, de-duplicated rows of every captured viewport, and [frame] is the
     * first captured frame (screen state and geometry). Pure — no device here.
     */
    fun analyzeScan(
        rows: List<WallCandidate>,
        frame: WallFrame,
        config: AutoWallsConfig,
        counters: WallCounters.Reading,
        builder: BuilderDetection.Reading,
        viewports: Int,
        bottomReached: Boolean,
        scanNote: String?,
        movementObserved: Boolean = true,
        stopReason: String? = null,
        at: Long = System.currentTimeMillis(),
        builderEvidence: String = WallBuilderState.EVIDENCE_LIVE,
        builderAge: String = "",
        /**
         * Round 4.4 Stage 6: the reserves the automatic currency choice must
         * keep. They come from the trigger settings, never from the screen.
         */
        reserves: WallTriggerConfig = WallTriggerConfig(),
        /**
         * Round 4.4 Stage 6: the storage capacity of each resource, or null
         * when it is unknown. An unknown capacity falls back to
         * "balance minus reserve" and the reason says so.
         */
        goldCapacity: Long? = null,
        elixirCapacity: Long? = null,
    ): AutoWallsScanReport {
        // Round 4.4 Stage 6: the currency choice is computed ONCE, from the
        // verified balances of this scan, and is then used as the first
        // ranking key. It is an ordering preference only: affordability stays
        // a separate, fail-closed fact.
        val currencyDecision = WallCurrencyStrategy.decide(
            config = config.selection,
            counters = counters,
            reserves = reserves,
            goldCapacity = goldCapacity,
            elixirCapacity = elixirCapacity,
        )
        val ranked = WallSelection.rank(rows, config.selection, currencyDecision.currency)
        val selected = ranked.firstOrNull()
        // Affordability is evaluated separately from selection. A selected row
        // whose balance could not be read stays UNKNOWN, and one the known
        // balance cannot cover is reported as not affordable instead of being
        // presented as a ready upgrade. Round 4.4 Stage 2: a stale or
        // single-sample reading is never treated as spendable.
        val affordability = WallAffordability.evaluate(
            selected,
            counters.gold,
            counters.elixir,
            goldState = counters.goldState(),
            elixirState = counters.elixirState()
        )
        val reason = when {
            rows.isEmpty() -> if (viewports > 0) {
                "Buildings & Heroes menu open — no wall rows found in $viewports scanned viewport(s)"
            } else {
                "no wall rows found on this frame"
            }
            ranked.isEmpty() -> "${rows.size} row(s) found, none pass Pay with " +
                "${currencyLabel(config.selection.currency)} and min confidence " +
                confidenceLabel(config.selection.minConfidence) +
                currencyPreferenceSuffix(currencyDecision)
            else -> null
        }
        val outcome = computeOutcome(
            rows = rows,
            bottomReached = bottomReached,
            movementObserved = movementObserved,
            scanNote = scanNote,
            stopReason = stopReason,
        )
        return AutoWallsScanReport(
            at = at,
            foregroundPackage = GAME_PACKAGE,
            gameForeground = true,
            captured = true,
            frameWidth = frame.width,
            frameHeight = frame.height,
            lineCount = frame.lines.size,
            screenState = frame.observation.state.name,
            screenConfidence = frame.observation.confidence,
            candidates = rows,
            eligible = ranked,
            selected = selected,
            reason = reason,
            strategy = config.selection.strategy,
            currency = config.selection.currency,
            minConfidence = config.selection.minConfidence,
            preferredCurrency = config.selection.preferredCurrency,
            smartCurrency = config.selection.smartCurrency,
            currencyPreference = currencyDecision.currency,
            currencyReason = currencyDecision.reason,
            allowTapping = config.allowTapping,
            goldBalance = counters.gold,
            elixirBalance = counters.elixir,
            goldStale = counters.goldStale,
            elixirStale = counters.elixirStale,
            goldState = counters.goldState(),
            elixirState = counters.elixirState(),
            goldStateReason = counters.goldStateReason(),
            elixirStateReason = counters.elixirStateReason(),
            viewports = viewports.coerceAtLeast(0),
            bottomReached = bottomReached,
            scanNote = scanNote,
            builderDetected = builder.status != BuilderDetection.Status.UNCERTAIN ||
                builder.builderApprenticeHelper || builder.bOBDetected ||
                builder.goblinBuilderOffer,
            builderStatus = builder.status.name,
            builderFree = builder.freeBuilders,
            builderTotal = builder.totalBuilders,
            builderBusy = builder.busyBuilders,
            builderGoblinOffer = builder.goblinBuilderOffer,
            builderGoblinKnown = builder.goblinOfferKnown,
            builderApprentice = builder.builderApprenticeHelper,
            builderBob = builder.bOBDetected,
            builderConfidence = builder.confidence,
            builderEvidence = builderEvidence,
            builderAge = builderAge,
            selectedAffordable = affordability.affordable,
            selectedAffordability = affordability.reason,
            outcome = outcome,
        )
    }

    /**
     * Computes the scan outcome from the traversal evidence. Evaluation order
     * is deliberate: a screen-state abort outranks everything else, then
     * identified rows, then wall-like-but-uncertain rows, then a verified-empty
     * list, then unreadable/viewport failures, then a scan that simply did not
     * prove its bottom.
     */
    private fun computeOutcome(
        rows: List<WallCandidate>,
        bottomReached: Boolean,
        movementObserved: Boolean,
        scanNote: String?,
        stopReason: String?,
    ): ScanOutcome {
        val aborted = stopReason == "screen-changed" ||
            scanNote?.contains("screen changed") == true ||
            scanNote?.contains("safety abort") == true
        if (aborted) return ScanOutcome.SCREEN_ABORT

        val identified = rows.any { it.state == WallRowState.IDENTIFIED }
        val hasRows = rows.isNotEmpty()

        // Identified rows: distinguish complete vs incomplete traversal.
        if (identified && bottomReached) return ScanOutcome.ROWS_DETECTED
        if (identified && !bottomReached) return ScanOutcome.PARTIAL_SCAN

        // Rows found but none reached IDENTIFIED: detectable but not selectable.
        if (hasRows && !identified) return ScanOutcome.WALL_LIKE_UNCERTAIN

        // Zero rows with a proven bottom: a genuine empty list.
        if (!hasRows && bottomReached && movementObserved) return ScanOutcome.VERIFIED_EMPTY

        // No rows, bottom not proven: distinguish unreadable from incomplete.
        val unreadable = stopReason == "unreadable-cap" ||
            scanNote?.contains("proved nothing") == true ||
            scanNote?.contains("no usable evidence") == true
        if (unreadable) return ScanOutcome.UNREADABLE

        // Scan ended without proving the bottom and without unreadable frames.
        return ScanOutcome.BOTTOM_UNCONFIRMED
    }

    /**
     * The wall list is not open (or its header could not be read), so the
     * scanner must not scroll blindly. The captured frame is still read for
     * the builder strip and the balances: those are independent of the wall
     * rows, and on the device a plainly visible `0/6 | 1/2 | 0/1` strip used
     * to be reported as "not detected" only because the header read failed.
     */
    fun listNotDetected(
        foregroundPackage: String?,
        config: AutoWallsConfig,
        at: Long = System.currentTimeMillis(),
        detail: String = "Buildings & Heroes list not detected - open the wall list, " +
            "then tap Scan screen again",
        frame: WallFrame? = null,
        builderBaseline: BuilderBaseline? = null
    ): AutoWallsScanReport {
        val folded = frame?.let {
            WallBuilderState.fold(
                current = BuilderDetection.detect(
                    it.lines, it.width, it.height, it.builderFaceAt
                ),
                previous = builderBaseline,
                now = at
            )
        }
        val builder = folded?.reading
        val counters = frame?.counters()
        return AutoWallsScanReport(
            at = at,
            foregroundPackage = foregroundPackage,
            gameForeground = isGameForeground(foregroundPackage),
            captured = true,
            frameWidth = frame?.width ?: 0,
            frameHeight = frame?.height ?: 0,
            lineCount = frame?.lines?.size ?: 0,
            screenState = frame?.observation?.state?.name ?: "",
            screenConfidence = frame?.observation?.confidence ?: 0f,
            reason = detail,
            strategy = config.selection.strategy,
            currency = config.selection.currency,
            minConfidence = config.selection.minConfidence,
            preferredCurrency = config.selection.preferredCurrency,
            smartCurrency = config.selection.smartCurrency,
            allowTapping = config.allowTapping,
            goldBalance = counters?.gold,
            elixirBalance = counters?.elixir,
            goldStale = counters?.goldStale ?: false,
            elixirStale = counters?.elixirStale ?: false,
            goldState = counters?.goldState() ?: BalanceState.UNREADABLE,
            elixirState = counters?.elixirState() ?: BalanceState.UNREADABLE,
            goldStateReason = counters?.goldStateReason().orEmpty(),
            elixirStateReason = counters?.elixirStateReason().orEmpty(),
            builderDetected = builder != null && (
                builder.status != BuilderDetection.Status.UNCERTAIN ||
                    builder.builderApprenticeHelper || builder.bOBDetected ||
                    builder.goblinBuilderOffer
                ),
            builderStatus = builder?.status?.name ?: "",
            builderFree = builder?.freeBuilders,
            builderTotal = builder?.totalBuilders,
            builderBusy = builder?.busyBuilders,
            builderGoblinOffer = builder?.goblinBuilderOffer ?: false,
            builderGoblinKnown = builder?.goblinOfferKnown ?: false,
            builderApprentice = builder?.builderApprenticeHelper ?: false,
            builderBob = builder?.bOBDetected ?: false,
            builderConfidence = builder?.confidence ?: 0f,
            builderEvidence = folded?.evidence ?: WallBuilderState.EVIDENCE_NONE,
            builderAge = folded?.age.orEmpty()
        )
    }

    /** The game was not on screen, so nothing was captured or selected. */
    /**
     * Refusal for a readable list that is provably NOT the wall list
     * (Round 4.1). Nothing was traversed and nothing was concluded: the report
     * keeps zero viewports, no bottom and no candidates, so a wrong menu can
     * never be presented as an empty village.
     */
    fun wrongScreen(
        foregroundPackage: String?,
        config: AutoWallsConfig,
        at: Long = System.currentTimeMillis(),
        detail: String,
        frame: WallFrame? = null,
        builderBaseline: BuilderBaseline? = null
    ): AutoWallsScanReport = listNotDetected(
        foregroundPackage = foregroundPackage,
        config = config,
        at = at,
        detail = detail,
        frame = frame,
        builderBaseline = builderBaseline
    ).copy(
        viewports = 0,
        bottomReached = false,
        scanNote = detail,
        outcome = ScanOutcome.BOTTOM_UNCONFIRMED
    )

    fun refused(
        foregroundPackage: String?,
        config: AutoWallsConfig,
        at: Long = System.currentTimeMillis()
    ): AutoWallsScanReport = AutoWallsScanReport(
        at = at,
        foregroundPackage = foregroundPackage,
        gameForeground = false,
        captured = false,
        reason = "Clash of Clans must be on screen (foreground: " +
            (foregroundPackage ?: "unreadable") + ")",
        strategy = config.selection.strategy,
        currency = config.selection.currency,
        minConfidence = config.selection.minConfidence,
        preferredCurrency = config.selection.preferredCurrency,
        smartCurrency = config.selection.smartCurrency,
        allowTapping = config.allowTapping
    )

    /** Capture or OCR failed; recorded as a report instead of a crash. */
    fun captureFailed(
        foregroundPackage: String?,
        config: AutoWallsConfig,
        at: Long = System.currentTimeMillis(),
        detail: String = "screen capture or OCR failed"
    ): AutoWallsScanReport = AutoWallsScanReport(
        at = at,
        foregroundPackage = foregroundPackage,
        gameForeground = isGameForeground(foregroundPackage),
        captured = false,
        reason = detail,
        strategy = config.selection.strategy,
        currency = config.selection.currency,
        minConfidence = config.selection.minConfidence,
        preferredCurrency = config.selection.preferredCurrency,
        smartCurrency = config.selection.smartCurrency,
        allowTapping = config.allowTapping
    )

    /**
     * Another scan holds the screen, so this scan never started. Fail-closed
     * (Round 3.5 conflict C1): a scan that cannot acquire the gate must not
     * observe or scroll the list at all — a concurrent second scan would move
     * rows between the other scan's capture and its reading.
     */
    fun gateRefused(
        foregroundPackage: String?,
        config: AutoWallsConfig,
        at: Long = System.currentTimeMillis(),
        scanId: Long = 0L
    ): AutoWallsScanReport = AutoWallsScanReport(
        at = at,
        scanId = scanId,
        foregroundPackage = foregroundPackage,
        gameForeground = isGameForeground(foregroundPackage),
        captured = false,
        reason = "scan gate unavailable: another scan holds the screen",
        strategy = config.selection.strategy,
        currency = config.selection.currency,
        minConfidence = config.selection.minConfidence,
        preferredCurrency = config.selection.preferredCurrency,
        smartCurrency = config.selection.smartCurrency,
        allowTapping = config.allowTapping
    )

    fun strategyLabel(strategy: WallSelectionStrategy): String = when (strategy) {
        WallSelectionStrategy.CHEAPEST_FIRST -> "Cheapest first"
        WallSelectionStrategy.HIGHEST_LEVEL_FIRST -> "Highest level"
        WallSelectionStrategy.LOWEST_LEVEL_FIRST -> "Lowest level"
        WallSelectionStrategy.FIRST_IN_LIST -> "List order"
        WallSelectionStrategy.CUSTOM -> "Custom"
    }

    fun criterionLabel(criterion: WallCriterion): String = when (criterion) {
        WallCriterion.CHEAPEST -> "Cheapest"
        WallCriterion.HIGHEST_LEVEL -> "Highest level"
        WallCriterion.LOWEST_LEVEL -> "Lowest level"
    }

    fun currencyLabel(currency: WallCurrency): String = when (currency) {
        WallCurrency.GOLD -> "Gold"
        WallCurrency.ELIXIR -> "Elixir"
        WallCurrency.BOTH -> "Both"
    }

    /**
     * Round 4.4 Stage 6: the currency preference, as one short clause.
     */
    fun preferredCurrencyLabel(currency: WallPreferredCurrency): String = currency.label

    /**
     * Round 4.4 Stage 6: the currency the strategy chose, as one short clause.
     */
    fun currencyPreferenceLabel(currency: WallCurrency?): String = when (currency) {
        WallCurrency.GOLD -> "Gold"
        WallCurrency.ELIXIR -> "Elixir"
        WallCurrency.BOTH -> "Both"
        null -> "no preference"
    }

    /** The preference clause appended to the "nothing was eligible" reason. */
    private fun currencyPreferenceSuffix(decision: WallCurrencyDecision): String {
        val chosen = decision.currency
        return if (chosen == null) {
            ""
        } else {
            " (preferred currency: ${currencyPreferenceLabel(chosen)})"
        }
    }

    fun confidenceLabel(value: Float): String =
        String.format(Locale.US, "%.2f", value.coerceIn(0f, 1f))

    fun priceLabel(value: Long): String = String.format(Locale.US, "%,d", value)

    /**
     * How many wall upgrades [balance] could pay for across [rows]: the cheapest
     * rows first, at most each row's read wall count (a row without one counts
     * as a single wall), stopping when nothing more is affordable. Rows with an
     * unreadable price are skipped. A null balance (unreadable counter) says
     * nothing, so the result is null too.
     */
    fun affordableWalls(rows: List<WallCandidate>, balance: Long?): Long? {
        balance ?: return null
        var remaining = balance
        var total = 0L
        for (candidate in rows.filter { it.price > 0L }.sortedBy { it.price }) {
            if (remaining < candidate.price) break
            val wallsInRow = (candidate.count ?: 1).coerceAtLeast(1).toLong()
            val affordable = minOf(wallsInRow, remaining / candidate.price)
            total += affordable
            remaining -= affordable * candidate.price
        }
        return total
    }
}
