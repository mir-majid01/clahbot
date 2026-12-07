package com.clahbot.walls

import android.content.Context
import com.clahbot.data.AppEventLog
import com.google.gson.Gson
import java.io.File

/** What a restart needs to know about a cut-off run, for diagnostics only. */
data class InterruptedRun(
    val state: AutoWallsState,
    val candidate: WallCandidate?,
    val updatedAt: Long,
    /** True when the confirm tap may already have been sent. */
    val tapMayHaveOccurred: Boolean
)

data class AutoWallsRecovery(
    val config: AutoWallsConfig,
    val interrupted: InterruptedRun?
)

/** One persisted Auto Walls 2.0 history record (PRD §9). */
data class WallHistoryEntry(
    val at: Long,
    val status: WallEventStatus,
    val level: Int,
    val price: Long,
    val currency: String,
    val detail: String = ""
)

/**
 * Persists Auto Walls 2.0 configuration, the live run snapshot, the trigger
 * state, the last scan and the upgrade history (PRD §11). All five files use
 * the same atomic-write + corrupt-quarantine pattern as the other
 * repositories, so a crash mid-write never destroys the previous copy.
 *
 * A run snapshot is written on every transition. [recover] never resumes an
 * interrupted run: it records the interruption in history, clears the run file
 * and leaves the machine to start idle, so the next attempt always re-scans and
 * re-validates the confirmation from scratch.
 */
class AutoWallsRepository internal constructor(
    private val configFile: File,
    private val runFile: File,
    private val historyFile: File,
    private val triggerFile: File = File(configFile.parentFile, TRIGGER_FILE),
    private val scanFile: File = File(configFile.parentFile, SCAN_FILE),
    private val builderFile: File = File(configFile.parentFile, BUILDER_FILE)
) {

    constructor(context: Context) : this(
        File(context.filesDir, CONFIG_FILE),
        File(context.filesDir, RUN_FILE),
        File(context.filesDir, HISTORY_FILE),
        File(context.filesDir, TRIGGER_FILE)
    )

    private val gson = Gson()

    // ---- configuration -----------------------------------------------------

    @Synchronized
    fun loadConfig(): AutoWallsConfig {
        val stored = readChecked(configFile, StoredConfig::class.java) ?: StoredConfig()
        return stored.toConfig()
    }

    @Synchronized
    fun saveConfig(config: AutoWallsConfig) {
        write(configFile, gson.toJson(StoredConfig.from(config)))
    }

    /**
     * Round 3.5 conflict C6: a restart never auto-enables real upgrade taps.
     * The persisted `allowTapping` field is UI switch state; when the
     * process's first repository instance is created it is cleared once, so
     * after every app restart the user must re-confirm the two-step switch
     * before any run can tap. The single dispatch gate remains the parameter
     * passed to [AutoWallsSession.start] — never this file.
     */
    @Synchronized
    internal fun clearTappingOnProcessStart() {
        val config = loadConfig()
        if (config.allowTapping) {
            saveConfig(config.copy(allowTapping = false))
            AppEventLog.log(
                "auto-walls-2.0 restart: tapping confirmation cleared, " +
                    "re-confirm the switch to enable taps"
            )
        }
    }

    // ---- combined trigger settings + counters ------------------------------

    @Synchronized
    fun loadTrigger(): WallTriggerState {
        val stored = readChecked(triggerFile, StoredTrigger::class.java) ?: return WallTriggerState()
        return WallTriggerState(
            config = stored.config?.toConfig() ?: WallTriggerConfig(),
            counters = stored.counters?.toCounters() ?: WallTriggerCounters()
        )
    }

    @Synchronized
    fun saveTrigger(state: WallTriggerState) {
        write(triggerFile, gson.toJson(StoredTrigger.from(state)))
    }

    // ---- live run snapshot -------------------------------------------------

    @Synchronized
    fun loadRun(): AutoWallsSnapshot? {
        val stored = readChecked(runFile, StoredRun::class.java) ?: return null
        val state = stored.state?.let { runCatching { AutoWallsState.valueOf(it) }.getOrNull() }
        if (state == null) {
            quarantine(runFile)
            return null
        }
        val id = stored.candidateId
        val candidate = if (id == null) {
            null
        } else {
            val level = stored.level
            val price = stored.price
            val currency = stored.currency
            if (level == null || price == null || currency == null) {
                quarantine(runFile)
                return null
            }
            WallCandidate(
                id = id,
                level = level,
                price = price,
                currency = currency,
                listIndex = stored.listIndex ?: 0,
                confidence = stored.confidence ?: 0f,
                count = stored.count
            )
        }
        return AutoWallsSnapshot(state, candidate, stored.scrolls)
    }

    @Synchronized
    fun saveRun(snapshot: AutoWallsSnapshot, at: Long = System.currentTimeMillis()) {
        val c = snapshot.candidate
        write(
            runFile,
            gson.toJson(
                StoredRun(
                    state = snapshot.state.name,
                    candidateId = c?.id,
                    level = c?.level,
                    price = c?.price,
                    currency = c?.currency,
                    listIndex = c?.listIndex,
                    confidence = c?.confidence,
                    count = c?.count,
                    scrolls = snapshot.scrolls,
                    updatedAt = at,
                    schemaVersion = SCHEMA_VERSION
                )
            )
        )
    }

    @Synchronized
    fun clearRun() {
        runFile.delete()
    }

    // ---- history -----------------------------------------------------------

    /** Newest first, bounded to [MAX_HISTORY] entries. */
    @Synchronized
    fun history(): List<WallHistoryEntry> {
        val stored = readChecked(historyFile, StoredHistory::class.java) ?: return emptyList()
        return stored.entries.orEmpty().mapNotNull { it.toEntry() }.asReversed()
    }

    @Synchronized
    fun record(event: WallEvent, at: Long = System.currentTimeMillis()) {
        appendHistory(
            WallHistoryEntry(at, event.status, event.level, event.price, event.currency, event.detail)
        )
    }

    @Synchronized
    fun clearHistory() {
        historyFile.delete()
    }

    /**
     * Round 4.4 Stage 7: what a "clear scan history" actually removed.
     *
     * The flags say what was there, so the UI can report honestly instead of
     * claiming a clean-up that had nothing to clean.
     */
    data class ClearedScanHistory(
        /** The last scan report (its row summary and stale candidates). */
        val removedScan: Boolean,
        /** The recorded upgrade outcomes. */
        val removedOutcomes: Boolean,
        /** The builder reading retained from the last scan. */
        val removedBuilderReading: Boolean,
        /** The interrupted-run snapshot of the last run. */
        val removedRun: Boolean,
    ) {
        val anything: Boolean
            get() = removedScan || removedOutcomes || removedBuilderReading || removedRun
    }

    /**
     * Round 4.4 Stage 7: clears the scan history and everything derived from
     * the last scan.
     *
     * Removed:
     *  - the last scan report (the wall rows, the summary and the stale
     *    candidates that were carried into the panel);
     *  - the recorded upgrade outcomes;
     *  - the builder reading retained from that scan;
     *  - the interrupted-run snapshot, so the next start does not resurrect a
     *    failed outcome into the freshly cleared history.
     *
     * Preserved:
     *  - the configuration, including the currency preference and the smart
     *    currency choice;
     *  - the trigger settings and their counters (macro data);
     *  - the imported village profiles — they live in their own repository and
     *    are never touched here.
     *
     * The caller must make sure no scan or upgrade is running: this method
     * only removes files, it cannot stop a live run.
     */
    @Synchronized
    fun clearScanHistory(): ClearedScanHistory {
        val cleared = ClearedScanHistory(
            removedScan = scanFile.exists(),
            removedOutcomes = historyFile.exists(),
            removedBuilderReading = builderFile.exists(),
            removedRun = runFile.exists(),
        )
        scanFile.delete()
        historyFile.delete()
        builderFile.delete()
        runFile.delete()
        return cleared
    }

    // ---- last scan (read-only diagnostics, Phase 1 UI) ---------------------

    /**
     * The last read-only scan report. A stored report is diagnostics only: it
     * can never turn tapping on, so [AutoWallsScanReport.allowTapping] is always
     * false after a reload.
     */
    @Synchronized
    fun loadScan(): AutoWallsScanReport? {
        val stored = readChecked(scanFile, StoredScan::class.java) ?: return null
        return stored.toReport()
    }

    @Synchronized
    fun saveScan(report: AutoWallsScanReport) {
        write(scanFile, gson.toJson(StoredScan.from(report)))
    }

    // ---- last validated builder reading ------------------------------------
    //
    // The builder strip does not change while the wall list is being scrolled
    // and no upgrade happens, so a validated `1/6 free` reading stays true
    // across scans. Persisting it separately lets the next scan report
    // "retained (12s ago)" instead of destroying a good count with one
    // unreadable follow-up frame.

    @Synchronized
    fun loadBuilderBaseline(): BuilderBaseline? =
        readChecked(builderFile, StoredBuilder::class.java)?.toBaseline()

    @Synchronized
    fun saveBuilderBaseline(baseline: BuilderBaseline?) {
        if (baseline == null) {
            builderFile.delete()
            return
        }
        write(builderFile, gson.toJson(StoredBuilder.from(baseline)))
    }

    // ---- restart recovery --------------------------------------------------

    /**
     * Reads the persisted config and resolves a run that was cut off. Pending
     * runs are recorded once in history and cleared; nothing is auto-repeated.
     */
    @Synchronized
    fun recover(at: Long = System.currentTimeMillis()): AutoWallsRecovery {
        val config = loadConfig()
        val run = loadRun() ?: return AutoWallsRecovery(config, null)
        if (run.state !in PENDING_STATES) {
            clearRun()
            return AutoWallsRecovery(config, null)
        }
        val tapMayHaveOccurred =
            run.state == AutoWallsState.EXECUTING_UPGRADE || run.state == AutoWallsState.VERIFYING_RESULT
        val updatedAt = readRunTime()
        val c = run.candidate
        appendHistory(
            WallHistoryEntry(
                at = at,
                status = WallEventStatus.FAILED,
                level = c?.level ?: 0,
                price = c?.price ?: 0L,
                currency = c?.currency ?: "unknown",
                detail = if (tapMayHaveOccurred) {
                    "interrupted during ${run.state}; outcome unknown after the confirm tap, not retried"
                } else {
                    "interrupted during ${run.state}; fresh scan required"
                }
            )
        )
        clearRun()
        return AutoWallsRecovery(config, InterruptedRun(run.state, c, updatedAt, tapMayHaveOccurred))
    }

    // ---- file helpers ------------------------------------------------------

    private fun appendHistory(entry: WallHistoryEntry) {
        val current = readChecked(historyFile, StoredHistory::class.java)?.entries.orEmpty()
        val next = (current + StoredHistoryEntry.from(entry)).takeLast(MAX_HISTORY)
        write(historyFile, gson.toJson(StoredHistory(next, SCHEMA_VERSION)))
    }

    private fun readRunTime(): Long {
        val stored = readChecked(runFile, StoredRun::class.java) ?: return 0L
        return stored.updatedAt
    }

    private fun <T> read(file: File, type: Class<T>): T? {
        if (!file.exists()) return null
        val parsed = runCatching { gson.fromJson(file.readText(), type) }.getOrElse {
            quarantine(file)
            return null
        }
        if (parsed == null) {
            quarantine(file)
            return null
        }
        return parsed
    }

    private fun write(file: File, text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }

    private fun quarantine(file: File) {
        try {
            file.renameTo(File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}"))
        } catch (_: Exception) {
            // Unreadable content is treated as absent; nothing else to preserve.
        }
    }

    /**
     * Root marker for the persisted walls files: every stored root carries the
     * schema version it was written with, so an older build can recognize a
     * file it cannot fully interpret instead of silently dropping fields.
     */
    private interface StoredFile {
        val schemaVersion: Int
    }

    /**
     * Reads a stored file and quarantines anything written by a newer build:
     * loading it here would drop its unknown fields on the next save, so the
     * bytes are preserved as `.corrupt-…` and the state is treated as absent.
     * A missing or older version (0 = the pre-versioning files) is accepted:
     * missing keys fall back to their stored defaults, and the next save
     * rewrites the file at the current version.
     */
    private fun <T : StoredFile> readChecked(file: File, type: Class<T>): T? {
        val parsed = read(file, type) ?: return null
        if (parsed.schemaVersion > SCHEMA_VERSION) {
            AppEventLog.log(
                "auto walls ${file.name}: schema ${parsed.schemaVersion} > $SCHEMA_VERSION, quarantined"
            )
            quarantine(file)
            return null
        }
        if (parsed.schemaVersion < SCHEMA_VERSION) {
            AppEventLog.log("auto walls ${file.name}: legacy schema ${parsed.schemaVersion}, upgraded on next save")
        }
        return parsed
    }

    // ---- stored (Gson-safe) shapes ----------------------------------------

    private data class StoredConfig(
        val enabled: Boolean = false,
        val strategy: String? = null,
        val customOrder: List<String>? = null,
        val currency: String? = null,
        val minConfidence: Float? = null,
        /** Round 4.4 Stage 6: the currency preference; absent in older files. */
        val preferredCurrency: String? = null,
        /** Round 4.4 Stage 6: the automatic currency choice; absent in older files. */
        val smartCurrency: Boolean? = null,
        val maxScrolls: Int? = null,
        val allowTapping: Boolean = false,
        /** Upgrade mode (ONE_WALL default vs BUDGET_MODE); absent in older files. */
        val upgradeMode: String? = null,
        override val schemaVersion: Int = 0
    ) : StoredFile {
        fun toConfig(): AutoWallsConfig = AutoWallsConfig(
            enabled = enabled,
            selection = WallSelectionConfig(
                strategy = strategy.enumOr(WallSelectionStrategy.CHEAPEST_FIRST),
                customOrder = customOrder.orEmpty()
                    .mapNotNull { name -> name.enumOrNull<WallCriterion>() },
                currency = currency.enumOr(WallCurrency.BOTH),
                minConfidence = (minConfidence ?: 0.6f).coerceIn(0f, 1f),
                preferredCurrency = preferredCurrency.enumOr(WallPreferredCurrency.BOTH_AUTOMATIC),
                smartCurrency = smartCurrency ?: false
            ),
            // UI switch state: stored so the overlay can display it. This is
            // NOT the dispatch gate — the single gate source is the parameter
            // to AutoWallsSession.start(), which the controller supplies from
            // this field only after the user's two-step confirm. The process's
            // first AutoWallsRepository instance clears it (C6), so a restart
            // always begins with tapping off.
            allowTapping = allowTapping,
            // Corrupt values must not turn into endless scrolling.
            maxScrolls = (maxScrolls ?: 4).coerceIn(0, 20),
            upgradeMode = upgradeMode.enumOr(WallUpgradeMode.ONE_WALL),
        )

        companion object {
            fun from(config: AutoWallsConfig) = StoredConfig(
                enabled = config.enabled,
                strategy = config.selection.strategy.name,
                customOrder = config.selection.customOrder.map { it.name },
                currency = config.selection.currency.name,
                minConfidence = config.selection.minConfidence,
                preferredCurrency = config.selection.preferredCurrency.name,
                smartCurrency = config.selection.smartCurrency,
                maxScrolls = config.maxScrolls,
                allowTapping = config.allowTapping,
                upgradeMode = config.upgradeMode.name,
                schemaVersion = SCHEMA_VERSION
            )
        }
    }

    private data class StoredRun(
        val state: String? = null,
        val candidateId: String? = null,
        val level: Int? = null,
        val price: Long? = null,
        val currency: String? = null,
        val listIndex: Int? = null,
        val confidence: Float? = null,
        val count: Int? = null,
        val scrolls: Int = 0,
        val updatedAt: Long = 0L,
        override val schemaVersion: Int = 0
    ) : StoredFile

    private data class StoredTrigger(
        val config: StoredTriggerConfig? = null,
        val counters: StoredTriggerCounters? = null,
        override val schemaVersion: Int = 0
    ) : StoredFile {
        companion object {
            fun from(state: WallTriggerState) = StoredTrigger(
                config = StoredTriggerConfig(
                    attacksBetweenUpgrades = state.config.attacksBetweenUpgrades,
                    goldThreshold = state.config.goldThreshold,
                    elixirThreshold = state.config.elixirThreshold,
                    goldReserve = state.config.goldReserve,
                    elixirReserve = state.config.elixirReserve,
                    cooldownMillis = state.config.cooldownMillis,
                    maxUpgradesPerSession = state.config.maxUpgradesPerSession,
                    maxUpgradesPerRun = state.config.maxUpgradesPerRun,
                    maxGoldSpendPerRun = state.config.maxGoldSpendPerRun,
                    maxElixirSpendPerRun = state.config.maxElixirSpendPerRun,
                    useAllAvailableAboveReserves = state.config.useAllAvailableAboveReserves,
                    maxTotalSpendPerRun = state.config.maxTotalSpendPerRun,
                ),
                counters = StoredTriggerCounters(
                    attacksSinceVerified = state.counters.attacksSinceVerified,
                    upgradesThisRun = state.counters.upgradesThisRun,
                    lastVerifiedAt = state.counters.lastVerifiedAt
                ),
                schemaVersion = SCHEMA_VERSION
            )
        }
    }

    private data class StoredTriggerConfig(
        val attacksBetweenUpgrades: Int? = null,
        val goldThreshold: Long? = null,
        val elixirThreshold: Long? = null,
        val goldReserve: Long? = null,
        val elixirReserve: Long? = null,
        val cooldownMillis: Long? = null,
        val maxUpgradesPerSession: Int? = null,
        val maxUpgradesPerRun: Int? = null,
        val maxGoldSpendPerRun: Long? = null,
        val maxElixirSpendPerRun: Long? = null,
        val useAllAvailableAboveReserves: Boolean? = null,
        val maxTotalSpendPerRun: Long? = null,
    ) {
        fun toConfig() = WallTriggerConfig(
            attacksBetweenUpgrades = (attacksBetweenUpgrades ?: 10).coerceAtLeast(0),
            goldThreshold = (goldThreshold ?: 5_000_000L).coerceAtLeast(0L),
            elixirThreshold = (elixirThreshold ?: 5_000_000L).coerceAtLeast(0L),
            goldReserve = (goldReserve ?: 1_000_000L).coerceAtLeast(0L),
            elixirReserve = (elixirReserve ?: 1_000_000L).coerceAtLeast(0L),
            cooldownMillis = (cooldownMillis ?: 0L).coerceAtLeast(0L),
            maxUpgradesPerSession = maxUpgradesPerSession?.takeIf { it >= 0 },
            maxUpgradesPerRun = maxUpgradesPerRun?.takeIf { it >= 0 },
            maxGoldSpendPerRun = maxGoldSpendPerRun?.takeIf { it >= 0L },
            maxElixirSpendPerRun = maxElixirSpendPerRun?.takeIf { it >= 0L },
            useAllAvailableAboveReserves = useAllAvailableAboveReserves ?: false,
            maxTotalSpendPerRun = maxTotalSpendPerRun?.takeIf { it >= 0L },
        )
    }

    private data class StoredTriggerCounters(
        val attacksSinceVerified: Int? = null,
        val upgradesThisRun: Int? = null,
        val lastVerifiedAt: Long? = null
    ) {
        fun toCounters() = WallTriggerCounters(
            attacksSinceVerified = (attacksSinceVerified ?: 0).coerceAtLeast(0),
            upgradesThisRun = (upgradesThisRun ?: 0).coerceAtLeast(0),
            lastVerifiedAt = lastVerifiedAt?.takeIf { it > 0L }
        )
    }

    private data class StoredScan(
        val at: Long = 0L,
        val foregroundPackage: String? = null,
        val gameForeground: Boolean = false,
        val captured: Boolean = false,
        val frameWidth: Int = 0,
        val frameHeight: Int = 0,
        val lineCount: Int = 0,
        val screenState: String? = null,
        val screenConfidence: Float? = null,
        val candidates: List<StoredScanCandidate>? = null,
        val eligible: List<StoredScanCandidate>? = null,
        val selected: StoredScanCandidate? = null,
        val reason: String? = null,
        val strategy: String? = null,
        val currency: String? = null,
        val minConfidence: Float? = null,
        /** Round 4.4 Stage 6 currency preference; absent in older files. */
        val preferredCurrency: String? = null,
        /** Round 4.4 Stage 6 automatic currency choice; absent in older files. */
        val smartCurrency: Boolean? = null,
        /** Round 4.4 Stage 6: the currency the strategy chose (null = none). */
        val currencyPreference: String? = null,
        /** Round 4.4 Stage 6: why that currency was chosen. */
        val currencyReason: String? = null,
        val allowTapping: Boolean = false,
        val goldBalance: Long? = null,
        val elixirBalance: Long? = null,
        val goldStale: Boolean = false,
        val elixirStale: Boolean = false,
        /** Round 4.4 Stage 2 balance state names; absent in older files. */
        val goldState: String? = null,
        val elixirState: String? = null,
        val goldStateReason: String? = null,
        val elixirStateReason: String? = null,
        val viewports: Int = 0,
        val bottomReached: Boolean = false,
        val scanNote: String? = null,
        val builderDetected: Boolean = false,
        val builderStatus: String? = null,
        val builderFree: Int? = null,
        val builderTotal: Int? = null,
        val builderBusy: Int? = null,
        val builderGoblinOffer: Boolean = false,
        /** True when the stored frame actually answered the Goblin-offer question. */
        val builderGoblinKnown: Boolean = false,
        /** Builder's Apprentice seen; separate from regular/Goblin builders. */
        val builderApprentice: Boolean = false,
        /** BOB seen; separate from regular/Goblin builders. */
        val builderBob: Boolean = false,
        val builderConfidence: Float? = null,
        /** live / retained / none (Round 3.5 Next Update). */
        val builderEvidence: String? = null,
        /** Age label of a retained builder reading. */
        val builderAge: String? = null,
        /** Affordability of the planner-selected row; null = unknown. */
        val selectedAffordable: Boolean? = null,
        val selectedAffordability: String? = null,
        /** Scan identity (Round 3.5 conflict C8); old files load as 0. */
        val scanId: Long = 0L,
        /** Active player tag when the scan ran; null in files written before it. */
        val profileTag: String? = null,
        /** Serialized [ScanOutcome] name; null in files written before Round 4.9. */
        val outcome: String? = null,
        override val schemaVersion: Int = 0
    ) : StoredFile {
        fun toReport(): AutoWallsScanReport {
            val storedSelected = selected?.toCandidate()
            val goldOk = goldBalance != null && goldBalance >= 0L
            val elixirOk = elixirBalance != null && elixirBalance >= 0L
            // Round 4.4 Stage 2: a file written before states existed cannot
            // prove its balance was independently verified, so it loads as
            // unverified (or stale when the old stale flag was set). That is
            // fail-closed: the user re-scans instead of authorizing from an
            // unverifiable old reading.
            val goldStateLoaded = goldState.enumOrNull<BalanceState>() ?: when {
                !goldOk -> BalanceState.UNREADABLE
                goldStale -> BalanceState.STALE
                else -> BalanceState.READABLE_BUT_UNVERIFIED
            }
            val elixirStateLoaded = elixirState.enumOrNull<BalanceState>() ?: when {
                !elixirOk -> BalanceState.UNREADABLE
                elixirStale -> BalanceState.STALE
                else -> BalanceState.READABLE_BUT_UNVERIFIED
            }
            val selectedState = when (storedSelected?.currency) {
                "gold" -> goldStateLoaded
                "elixir" -> elixirStateLoaded
                else -> BalanceState.CURRENCY_UNKNOWN
            }
            // Never carry a positive affordability verdict from a file whose
            // balance cannot be proven live and verified.
            val storedAffordable = selectedAffordable?.takeIf { selectedState.authorizes }
            val storedAffordability = if (selectedAffordable != null && !selectedState.authorizes) {
                when (selectedState) {
                    BalanceState.STALE ->
                        "the stored balance is stale - affordability unknown; scan again"
                    BalanceState.READABLE_BUT_UNVERIFIED ->
                        "the stored balance was not independently verified - affordability " +
                            "unknown; scan again"
                    BalanceState.UNREADABLE ->
                        "the stored balance is unreadable - affordability unknown; scan again"
                    BalanceState.CURRENCY_UNKNOWN ->
                        "the stored wall's payment currency is unknown - affordability unknown"
                    BalanceState.READABLE_AND_VERIFIED -> selectedAffordability.orEmpty()
                }
            } else {
                selectedAffordability.orEmpty()
            }
            return AutoWallsScanReport(
                at = at,
                foregroundPackage = foregroundPackage,
                gameForeground = gameForeground,
                captured = captured,
                frameWidth = frameWidth.coerceAtLeast(0),
                frameHeight = frameHeight.coerceAtLeast(0),
                lineCount = lineCount.coerceAtLeast(0),
                screenState = screenState.orEmpty(),
                screenConfidence = (screenConfidence ?: 0f).coerceIn(0f, 1f),
                candidates = candidates.orEmpty().take(MAX_SCAN_ROWS)
                    .mapNotNull { it.toCandidate() },
                eligible = eligible.orEmpty().take(MAX_SCAN_ROWS)
                    .mapNotNull { it.toCandidate() },
                selected = storedSelected,
                reason = reason,
                strategy = strategy.enumOr(WallSelectionStrategy.CHEAPEST_FIRST),
                currency = currency.enumOr(WallCurrency.BOTH),
                minConfidence = (minConfidence ?: 0.6f).coerceIn(0f, 1f),
                preferredCurrency = preferredCurrency.enumOr(WallPreferredCurrency.BOTH_AUTOMATIC),
                smartCurrency = smartCurrency ?: false,
                // "Both" is a filter, never a preference: a stored file that
                // carries it is read as "no preference".
                currencyPreference = currencyPreference.enumOrNull<WallCurrency>()
                    ?.takeIf { it != WallCurrency.BOTH },
                currencyReason = currencyReason.orEmpty(),
                // A stored report must never claim it unlocked tapping.
                allowTapping = false,
                // A negative stored balance is garbage, never a real reading.
                goldBalance = goldBalance?.takeIf { it >= 0L },
                elixirBalance = elixirBalance?.takeIf { it >= 0L },
                // Stale is only believable when there is a value to carry.
                goldStale = goldStale && goldOk,
                elixirStale = elixirStale && elixirOk,
                goldState = goldStateLoaded,
                elixirState = elixirStateLoaded,
                goldStateReason = goldStateReason.orEmpty(),
                elixirStateReason = elixirStateReason.orEmpty(),
                viewports = viewports.coerceAtLeast(0),
                bottomReached = bottomReached,
                scanNote = scanNote,
                builderDetected = builderDetected,
                builderStatus = builderStatus.orEmpty(),
                builderFree = builderFree?.takeIf { it >= 0 },
                builderTotal = builderTotal?.takeIf { it >= 0 },
                builderBusy = builderBusy?.takeIf { it >= 0 },
                builderGoblinOffer = builderGoblinOffer,
                builderGoblinKnown = builderGoblinKnown,
                builderApprentice = builderApprentice,
                builderBob = builderBob,
                builderConfidence = (builderConfidence ?: 0f).coerceIn(0f, 1f),
                builderEvidence = builderEvidence.orEmpty(),
                builderAge = builderAge.orEmpty(),
                selectedAffordable = storedAffordable,
                selectedAffordability = storedAffordability,
                // 0 marks a report built outside a gate-owning scan, or a scan
                // written by an older build (conflict C8).
                scanId = scanId,
                profileTag = profileTag,
                outcome = loadedOutcome(
                    outcome = outcome,
                    captured = captured,
                    viewports = viewports.coerceAtLeast(0),
                    bottomReached = bottomReached,
                    candidates = candidates.orEmpty().take(MAX_SCAN_ROWS)
                        .mapNotNull { it.toCandidate() },
                    scanNote = scanNote
                )
            )
        }

        companion object {
            fun from(report: AutoWallsScanReport) = StoredScan(
                at = report.at,
                foregroundPackage = report.foregroundPackage,
                gameForeground = report.gameForeground,
                captured = report.captured,
                frameWidth = report.frameWidth,
                frameHeight = report.frameHeight,
                lineCount = report.lineCount,
                screenState = report.screenState,
                screenConfidence = report.screenConfidence,
                candidates = report.candidates.map { StoredScanCandidate.from(it) },
                eligible = report.eligible.map { StoredScanCandidate.from(it) },
                selected = report.selected?.let { StoredScanCandidate.from(it) },
                reason = report.reason,
                strategy = report.strategy.name,
                currency = report.currency.name,
                minConfidence = report.minConfidence,
                preferredCurrency = report.preferredCurrency.name,
                smartCurrency = report.smartCurrency,
                currencyPreference = report.currencyPreference?.name,
                currencyReason = report.currencyReason,
                allowTapping = report.allowTapping,
                goldBalance = report.goldBalance,
                elixirBalance = report.elixirBalance,
                goldStale = report.goldStale,
                elixirStale = report.elixirStale,
                goldState = report.goldState.name,
                elixirState = report.elixirState.name,
                goldStateReason = report.goldStateReason,
                elixirStateReason = report.elixirStateReason,
                viewports = report.viewports,
                bottomReached = report.bottomReached,
                scanNote = report.scanNote,
                builderDetected = report.builderDetected,
                builderStatus = report.builderStatus,
                builderFree = report.builderFree,
                builderTotal = report.builderTotal,
                builderBusy = report.builderBusy,
                builderGoblinOffer = report.builderGoblinOffer,
                builderGoblinKnown = report.builderGoblinKnown,
                builderApprentice = report.builderApprentice,
                builderBob = report.builderBob,
                builderConfidence = report.builderConfidence,
                builderEvidence = report.builderEvidence,
                builderAge = report.builderAge,
                selectedAffordable = report.selectedAffordable,
                selectedAffordability = report.selectedAffordability,
                scanId = report.scanId,
                profileTag = report.profileTag,
                outcome = report.outcome.name,
                schemaVersion = SCHEMA_VERSION
            )
        }

        private fun loadedOutcome(
            outcome: String?,
            captured: Boolean,
            viewports: Int,
            bottomReached: Boolean,
            candidates: List<WallCandidate>,
            scanNote: String?
        ): ScanOutcome {
            outcome.enumOrNull<ScanOutcome>()?.let { return it }
            if (!captured || viewports <= 0) return ScanOutcome.BOTTOM_UNCONFIRMED
            if (scanNote?.contains("screen changed") == true ||
                scanNote?.contains("safety abort") == true
            ) {
                return ScanOutcome.SCREEN_ABORT
            }
            val hasIdentified = candidates.any { it.state == WallRowState.IDENTIFIED }
            return when {
                hasIdentified && bottomReached -> ScanOutcome.ROWS_DETECTED
                hasIdentified -> ScanOutcome.PARTIAL_SCAN
                candidates.isNotEmpty() -> ScanOutcome.WALL_LIKE_UNCERTAIN
                bottomReached -> ScanOutcome.VERIFIED_EMPTY
                scanNote?.contains("proved nothing") == true ||
                    scanNote?.contains("no usable evidence") == true -> ScanOutcome.UNREADABLE
                else -> ScanOutcome.BOTTOM_UNCONFIRMED
            }
        }
    }

    private data class StoredScanCandidate(
        val id: String? = null,
        val level: Int? = null,
        val price: Long? = null,
        val currency: String? = null,
        val listIndex: Int? = null,
        val confidence: Float? = null,
        val count: Int? = null,
        /** The OCR title this row was anchored on ("Wall x 317"). */
        val title: String? = null,
        /** IDENTIFIED / PARTIAL / UNCERTAIN; absent in files written before it existed. */
        val state: String? = null
    ) {
        /** Unreadable identity/level/price/currency rows are dropped, never guessed. */
        fun toCandidate(): WallCandidate? {
            val id = id ?: return null
            val level = level ?: return null
            val price = price ?: return null
            val currency = currency ?: return null
            val confidence = (confidence ?: 0f).coerceIn(0f, 1f)
            return WallCandidate(
                id = id,
                level = level.coerceAtLeast(0),
                price = price.coerceAtLeast(0L),
                currency = currency,
                listIndex = (listIndex ?: 0).coerceAtLeast(0),
                confidence = confidence,
                count = count?.takeIf { it >= 0 },
                title = title,
                // A file written before row states existed still carries the
                // old confidence: only a strong reading may be treated as a
                // full identity, everything else stays explicitly uncertain.
                state = state?.let { name ->
                    runCatching { WallRowState.valueOf(name) }.getOrNull()
                } ?: if (confidence >= LEGACY_IDENTIFIED_CONFIDENCE) {
                    WallRowState.IDENTIFIED
                } else {
                    WallRowState.UNCERTAIN
                }
            )
        }

        companion object {
            fun from(candidate: WallCandidate) = StoredScanCandidate(
                id = candidate.id,
                level = candidate.level,
                price = candidate.price,
                currency = candidate.currency,
                listIndex = candidate.listIndex,
                confidence = candidate.confidence,
                count = candidate.count,
                title = candidate.title,
                state = candidate.state.name
            )

            /** Confidence the old detector used for a fully read wall row. */
            private const val LEGACY_IDENTIFIED_CONFIDENCE = 0.6f
        }
    }

    /**
     * The last validated builder reading. Kept in its own file so a scan that
     * cannot read the strip never destroys the last good count.
     */
    private data class StoredBuilder(
        val free: Int? = null,
        val total: Int? = null,
        val busy: Int? = null,
        val goblinOffer: Boolean = false,
        val goblinKnown: Boolean = false,
        /** Builder's Apprentice seen on the same validated frame. */
        val apprentice: Boolean = false,
        /** BOB seen on the same validated frame. */
        val bob: Boolean = false,
        val confidence: Float? = null,
        val at: Long = 0L,
        val evidence: String? = null,
        override val schemaVersion: Int = 0
    ) : StoredFile {
        fun toBaseline(): BuilderBaseline? {
            val freeValue = free?.takeIf { it >= 0 } ?: return null
            val totalValue = total?.takeIf { it >= 0 } ?: return null
            if (freeValue > totalValue) return null
            return BuilderBaseline(
                free = freeValue,
                total = totalValue,
                busy = (busy ?: (totalValue - freeValue)).coerceAtLeast(0),
                goblinOffer = goblinOffer,
                goblinKnown = goblinKnown,
                apprentice = apprentice,
                bob = bob,
                confidence = (confidence ?: 0f).coerceIn(0f, 1f),
                at = at.coerceAtLeast(0L),
                evidence = evidence.orEmpty().ifEmpty { "builder strip" }
            )
        }

        companion object {
            fun from(baseline: BuilderBaseline) = StoredBuilder(
                free = baseline.free,
                total = baseline.total,
                busy = baseline.busy,
                goblinOffer = baseline.goblinOffer,
                goblinKnown = baseline.goblinKnown,
                apprentice = baseline.apprentice,
                bob = baseline.bob,
                confidence = baseline.confidence,
                at = baseline.at,
                evidence = baseline.evidence,
                schemaVersion = SCHEMA_VERSION
            )
        }
    }

    private data class StoredHistory(
        /** Nullable: Gson bypasses the constructor, so a missing key arrives as null. */
        val entries: List<StoredHistoryEntry>? = null,
        override val schemaVersion: Int = 0
    ) : StoredFile

    private data class StoredHistoryEntry(
        val at: Long = 0L,
        val status: String? = null,
        val level: Int = 0,
        val price: Long = 0L,
        val currency: String = "",
        val detail: String = ""
    ) {
        fun toEntry(): WallHistoryEntry? {
            val parsed = status?.let { runCatching { WallEventStatus.valueOf(it) }.getOrNull() }
                ?: return null
            return WallHistoryEntry(at, parsed, level, price, currency, detail)
        }

        companion object {
            fun from(entry: WallHistoryEntry) = StoredHistoryEntry(
                at = entry.at,
                status = entry.status.name,
                level = entry.level,
                price = entry.price,
                currency = entry.currency,
                detail = entry.detail
            )
        }
    }

    companion object {
        private const val CONFIG_FILE = "auto_walls_config.json"
        private const val RUN_FILE = "auto_walls_run.json"
        private const val HISTORY_FILE = "auto_walls_history.json"
        private const val TRIGGER_FILE = "auto_walls_trigger.json"
        private const val SCAN_FILE = "auto_walls_scan.json"
        private const val BUILDER_FILE = "auto_walls_builder.json"
        private const val SCHEMA_VERSION = 1

        private const val MAX_HISTORY = 200
        private const val MAX_SCAN_ROWS = 200

        private val PENDING_STATES = setOf(
            AutoWallsState.EVALUATING_CONDITIONS,
            AutoWallsState.OPENING_UPGRADE_LIST,
            AutoWallsState.SCANNING_WALLS,
            AutoWallsState.RANKING_CANDIDATES,
            AutoWallsState.SELECTING_WALL,
            AutoWallsState.VALIDATING_CONFIRMATION,
            AutoWallsState.EXECUTING_UPGRADE,
            AutoWallsState.VERIFYING_RESULT
        )

        @Volatile
        private var instance: AutoWallsRepository? = null

        fun get(context: Context): AutoWallsRepository =
            instance ?: synchronized(this) {
                instance ?: AutoWallsRepository(context.applicationContext).also { created ->
                    instance = created
                    // Round 3.5 conflict C6: the process's first repository
                    // instance clears the persisted tapping confirmation, so
                    // a restart always begins with tapping off and the user
                    // must re-confirm the switch. Fires once per process —
                    // a service recreation within a live process does not
                    // wipe a switch the user just confirmed.
                    created.clearTappingOnProcessStart()
                }
            }
    }
}

private inline fun <reified T : Enum<T>> String?.enumOr(fallback: T): T =
    this?.let { name -> runCatching { enumValueOf<T>(name) }.getOrNull() } ?: fallback

private inline fun <reified T : Enum<T>> String?.enumOrNull(): T? =
    this?.let { name -> runCatching { enumValueOf<T>(name) }.getOrNull() }

/**
 * Wires a machine to the repository: every transition updates the run file and
 * every milestone is appended to history. [start] performs restart recovery
 * first, so a crash mid-upgrade is recorded instead of silently retried.
 */
class AutoWallsSession(
    private val repository: AutoWallsRepository,
    private val now: () -> Long = System::currentTimeMillis
) : AutoWallsMachine.Observer {

    var machine: AutoWallsMachine? = null
        private set

    var recovery: AutoWallsRecovery? = null
        private set

    fun start(allowTapping: Boolean = false): AutoWallsMachine {
        val recovered = repository.recover(now())
        recovery = recovered
        // The tap gate is supplied by the build/runner — never restored from
        // disk here. The stored config field is UI switch state only; the
        // process's first repository instance clears it once per restart
        // (conflict C6), so the controller can only pass true after the
        // user's two-step confirm in this process.
        val config = recovered.config.copy(allowTapping = allowTapping)
        // A run boundary resets the per-run upgrade counter (PRD §5.4). Without
        // this the persisted count would survive into the next run and
        // maxUpgradesPerRun would silently behave like a per-install limit.
        // Attacks-since-verified and cooldown counters are intentionally kept:
        // only a verified upgrade resets those.
        val trigger = repository.loadTrigger()
        if (trigger.counters.upgradesThisRun != 0) {
            repository.saveTrigger(trigger.copy(counters = trigger.counters.onRunStarted()))
            AppEventLog.log(
                "auto walls run start: upgradesThisRun reset (was ${trigger.counters.upgradesThisRun})"
            )
        }
        return AutoWallsMachine(config, this).also { machine = it }
    }

    /** The persisted combined-trigger settings and waiting counters (PRD §11). */
    fun loadTriggerState(): WallTriggerState = repository.loadTrigger()

    fun saveTriggerState(state: WallTriggerState) = repository.saveTrigger(state)

    /**
     * Evaluates the combined AND trigger against the persisted settings/counters
     * and the machine's manual selection. The caller feeds the result to
     * [AutoWallsMachine.onTrigger]; this never taps or upgrades on its own, and a
     * disabled machine still refuses the result at its own state guard.
     */
    fun evaluateTrigger(evidence: TriggerEvidence): TriggerEvaluation {
        val state = repository.loadTrigger()
        return AutoWallsTrigger.evaluate(
            state.config,
            machine?.selection ?: WallSelectionConfig(),
            state.counters,
            evidence
        )
    }

    override fun onSnapshot(snapshot: AutoWallsSnapshot) {
        if (snapshot.state == AutoWallsState.DISABLED) {
            repository.clearRun()
        } else {
            repository.saveRun(snapshot, now())
        }
    }

    override fun onEvent(event: WallEvent) {
        repository.record(event, now())
    }
}
