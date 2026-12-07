package com.clahbot.walls.village

import com.clahbot.walls.AutoWallsRepository
import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.TargetFollowReport
import com.clahbot.walls.WallSelectionConfig
import com.clahbot.walls.WallTriggerConfig
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Local repository for imported village profiles and the shared planner state.
 *
 * Follows the established persistence pattern of this app (see
 * `MacroRepository` / `AutoWallsRepository`): a single Gson JSON file in
 * `filesDir`, schema-version envelope, temp-write + atomic rename,
 * corrupt-file quarantine, and a [StateFlow] for UI observers. Both the
 * dashboard and the floating controller must consume this one repository —
 * no second profile store may be created.
 *
 * Guarantees required by the Round 3.5 brief:
 * - A failed import never destroys a previously valid profile.
 * - The original imported JSON is stored verbatim and never mutated; progress
 *   lives in separate fields.
 * - Each profile keeps its own wall-level priority order, progress and
 *   upgrade history.
 * - Re-importing the same tag replaces the inventory snapshot (a fresh export
 *   already reflects completed upgrades) but preserves priority order and
 *   upgrade history.
 * - Selecting a profile is explicit. Importing another account never changes
 *   the active profile.
 * - Verification is session-only. A process restart always starts unverified,
 *   even when the selected profile was persisted.
 * - Live scan evidence is bound to an explicit process-session token and a
 *   freshness window. Persisted, old or superseded reports are rejected.
 */
class VillageProfileRepository internal constructor(
    private val dir: File,
    private val reservesProvider: () -> WallTriggerConfig = { WallTriggerConfig() },
    /**
     * When true the persisted profiles are loaded on [Dispatchers.IO] instead
     * of inside the constructor.
     *
     * Production always defers: [get] is called from composition / service
     * setup on the main thread, and this file can hold several multi-megabyte
     * verbatim exports plus history. Reading and Gson-parsing it there blocked
     * the main thread long enough for Android to show "AutoClash has stopped
     * responding" when the Planner was opened. Tests and explicit callers keep
     * the synchronous constructor so a freshly built repository is usable
     * immediately.
     */
    private val deferInitialLoad: Boolean = false,
) {

    // --- stored shape --------------------------------------------------------------

    /**
     * Persistent envelope.
     *
     * The file is a union of the two schema-v1 lineages that ran in parallel
     * (one added `verification*` fields, the other added `warnings` and
     * `consumedEventIds`). Both wrote `schemaVersion = 1`, so version 1 alone
     * cannot tell which fields are present; every field is therefore nullable
     * and migration backfills it. Writes always use [SCHEMA_VERSION] (2).
     */
    data class StoredFile(
        val schemaVersion: Int = SCHEMA_VERSION,
        val profiles: List<StoredProfile>? = emptyList(),
        val activeTag: String? = null,
        val consumedEventIds: List<String>? = emptyList(),
    )

    data class StoredProfile(
        val tag: String,
        /** User-defined display name; the canonical player tag remains the unique account key. */
        val displayName: String? = null,
        val importedAtMillis: Long = 0L,
        val parserVersion: Int = 0,
        val originalJson: String = "",
        val village: NormalizedVillage?,
        val warnings: List<String>? = emptyList(),
        val priorityOrder: List<Int>? = emptyList(),
        val history: List<WallUpgradeRecord>? = emptyList(),
        val progress: WallProgress? = null,
        /** Persisted [ProfileVerification.State] name; null = never verified. */
        val verificationState: String? = null,
        // Nullable because a v1 file from the planner lineage never wrote it;
        // Gson leaves absent fields null even for a non-null Kotlin type.
        val verificationDetail: String? = null,
        val verifiedAtMillis: Long = 0L,
        /**
         * Audit record written when a re-import deliberately replaced an older
         * (or differently-timed) source snapshot while progress existed. It is
         * kept in the profile so the transition can be reviewed later; it never
         * restores or replays the old progress.
         */
        val baseline: BaselineTransition? = null,
    )

    /**
     * One auditable source-snapshot transition. [previousVerified] is a copy of
     * the ledger that was reset, not a live counter: the imported JSON is still
     * the only source of truth for inventory.
     */
    data class BaselineTransition(
        val atMillis: Long,
        val previousImportedAtMillis: Long,
        val previousExportTimestampMillis: Long,
        val newExportTimestampMillis: Long,
        val previousVerifiedUpgrades: Map<Int, Int>,
        val previousHistorySize: Int,
        val reason: String,
    )

    companion object {
        /**
         * Current on-disk schema.
         *
         * 2 = union of the verification fields (legacy `round3.5` lineage) and
         *     the warnings/consumedEventIds fields (planner lineage). Version 1
         *     files from either lineage are read and migrated in place; the
         *     original text is copied to [BACKUP_SUFFIX] once before the first
         *     migrated write.
         */
        const val SCHEMA_VERSION = 2
        const val BACKUP_SUFFIX = "v1-backup"
        /** Copy kept when a v1 file holds records the current schema cannot hold. */
        const val UNREPRESENTABLE_SUFFIX = "v1-unrepresentable"
        const val FILE_NAME = "village_profiles.json"
        const val MAX_HISTORY = 200
        const val MAX_IMPORT_BYTES = 2 * 1024 * 1024
        /** Maximum age accepted for evidence published into a live scan session. */
        const val MAX_LIVE_SCAN_AGE_MILLIS: Long = 5L * 60L * 1_000L

        @Volatile
        private var shared: VillageProfileRepository? = null

        fun get(context: android.content.Context): VillageProfileRepository {
            shared?.let { return it }
            synchronized(this) {
                shared?.let { return it }
                val created = VillageProfileRepository(
                    context.filesDir,
                    reservesProvider = { AutoWallsRepository(context).loadTrigger().config },
                    deferInitialLoad = true,
                )
                shared = created
                return created
            }
        }

        /** Test-only: replace the shared instance. */
        fun replaceSharedForTests(repository: VillageProfileRepository?) {
            synchronized(this) { shared = repository }
        }
    }

    // --- UI-facing state -------------------------------------------------------------

    data class VillageProfile(
        val tag: String,
        /** User-defined display name; the canonical player tag remains the unique account key. */
        val displayName: String? = null,
        val importedAtMillis: Long,
        val parserVersion: Int,
        val originalJson: String,
        val village: NormalizedVillage,
        val warnings: List<String>,
        val priorityOrder: List<Int>,
        val history: List<WallUpgradeRecord>,
        val progress: WallProgress,
        /** Verification recorded for this account (persisted across restarts). */
        val verificationState: ProfileVerification.State = ProfileVerification.State.NONE,
        val verificationDetail: String = "",
        val verifiedAtMillis: Long = 0L,
    )

    /** One shared state observed by the dashboard and floating controller. */
    data class State(
        val profiles: List<VillageProfile> = emptyList(),
        val activeTag: String? = null,
        val verification: ProfileVerification = ProfileVerification(activeTag = null),
        val runtime: VillagePlannerRuntime = VillagePlannerRuntime(),
        /**
         * True while a deferred initial load is still reading this file. The
         * UI shows a loading state instead of "no profile imported", which is
         * a different fact.
         */
        val loading: Boolean = false,
    )

    sealed interface ImportResult {
        data class Success(val profile: VillageProfile) : ImportResult
        data class Failure(val errors: List<String>) : ImportResult
        /**
         * The incoming snapshot would replace a profile that already has
         * confirmed progress (or is older than the stored export). Nothing has
         * been written: the caller must confirm the baseline transition.
         */
        data class NeedsBaselineConfirmation(
            val tag: String,
            val previousExportTimestampMillis: Long,
            val newExportTimestampMillis: Long,
            val verifiedUpgrades: Map<Int, Int>,
            val detail: String,
        ) : ImportResult
    }

    sealed interface SelectionResult {
        data class Selected(val tag: String) : SelectionResult
        data object Cleared : SelectionResult
        data class Failure(val reason: String) : SelectionResult
    }

    /** Result of publishing a scan as current, session-bound live evidence. */
    sealed interface ScanPublishResult {
        data class Accepted(val scanId: Long) : ScanPublishResult
        data class Rejected(val reason: String) : ScanPublishResult
    }

    private data class AcceptedScan(
        val sessionId: String,
        val scanId: Long,
        val atMillis: Long,
        val report: AutoWallsScanReport,
        val selection: WallSelectionConfig,
    )

    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val mutex = Mutex()
    private var liveScanSession: VillageLiveScanSession? = null
    private var liveReserves: WallTriggerConfig = reservesProvider()
    private var acceptedScan: AcceptedScan? = null
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val persistedEventIds: MutableSet<String> = mutableSetOf()

    /** Loads the profile file off the caller's thread when construction defers. */
    private val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var initialLoadJob: Job? = null

    /** True once this instance has read the file under [mutex] at least once. */
    @Volatile
    private var loadedFromDisk: Boolean = false

    init {
        if (deferInitialLoad) {
            // Publish the loading state before returning, so the first
            // composition renders "loading" rather than an empty planner.
            _state.value = _state.value.copy(loading = true)
            initialLoadJob = loadScope.launch {
                mutex.withLock {
                    if (!loadedFromDisk) {
                        runCatching {
                            reloadStateLocked(
                                resetVerification = true,
                                restorePersistedVerification = true,
                            )
                        }.onFailure { error ->
                            _state.value = _state.value.copy(loading = false)
                            lastLoadError = error.message ?: error.javaClass.simpleName
                        }
                    }
                }
            }
        } else {
            // Synchronous read for tests and explicit callers: the UI sees the
            // persisted profiles immediately; later changes flow through the mutex.
            runCatching {
                reloadStateLocked(resetVerification = true, restorePersistedVerification = true)
            }
        }
    }

    /** Last deferred-load failure, or null. Never cleared implicitly. */
    @Volatile
    var lastLoadError: String? = null
        private set

    /**
     * Waits for a deferred initial load. No-op when the repository loaded in
     * its constructor. Safe to call repeatedly and from any coroutine.
     */
    suspend fun awaitInitialLoad() {
        initialLoadJob?.join()
    }

    // --- import --------------------------------------------------------------------

    /**
     * Imports JSON text (from paste or a SAF file read — the caller owns the
     * file handle; this repository only ever sees text). On failure nothing
     * on disk changes. Import never selects or switches the active profile.
     * [nowMillis] records the local import time; [validationNowMillis] is the
     * reference clock used only to reject materially future export timestamps.
     */
    suspend fun import(
        json: String,
        nowMillis: Long = System.currentTimeMillis(),
        validationNowMillis: Long = System.currentTimeMillis(),
        confirmBaselineTransition: Boolean = false,
    ): ImportResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val size = json.toByteArray(StandardCharsets.UTF_8).size
                if (size > MAX_IMPORT_BYTES) {
                    return@withLock ImportResult.Failure(
                        listOf("village JSON is too large ($size bytes; maximum $MAX_IMPORT_BYTES)")
                    )
                }
                when (val parsed = VillageExportParser.parse(json, nowMillis = validationNowMillis)) {
                    is VillageExportParser.Result.Failure -> ImportResult.Failure(parsed.errors)
                    is VillageExportParser.Result.Success -> {
                        val file = readLocked()
                        val tag = parsed.village.normalized.tag
                        val existing = file.profiles.orEmpty().firstOrNull { it.tag == tag }
                        val existingHistory = existing?.history.orEmpty()
                        val previousVerified = existing?.progress?.verifiedUpgrades.orEmpty()
                        val previousVerifiedTotal = previousVerified.values.sum()
                        val existingExport = existing?.village?.exportTimestampMillis ?: 0L
                        val arrivingExport = parsed.village.normalized.exportTimestampMillis
                        val olderSnapshot = existingExport > 0L && arrivingExport > 0L &&
                            arrivingExport < existingExport
                        val needsBaselineAudit = existing != null &&
                            (previousVerifiedTotal > 0 || olderSnapshot)
                        if (needsBaselineAudit && !confirmBaselineTransition) {
                            val details = buildList {
                                if (previousVerifiedTotal > 0) {
                                    add("$previousVerifiedTotal confirmed upgrade(s) would be reset")
                                }
                                if (olderSnapshot) {
                                    add(
                                        "the new export is older than the stored one " +
                                            "($arrivingExport < $existingExport)"
                                    )
                                }
                            }
                            return@withLock ImportResult.NeedsBaselineConfirmation(
                                tag = tag,
                                previousExportTimestampMillis = existingExport,
                                newExportTimestampMillis = arrivingExport,
                                verifiedUpgrades = previousVerified,
                                detail = "Re-importing $tag would replace its source snapshot: " +
                                    details.joinToString("; ") +
                                    ". Confirm to record an auditable baseline transition.",
                            )
                        }
                        val historyValidation = WallInventoryMath.validateProgress(
                            WallProgress(),
                            existingHistory,
                        )
                        val warnings = mutableListOf<String>()
                        if (!historyValidation.valid) {
                            warnings += "saved upgrade history is malformed; it was preserved for audit " +
                                "but progress remains uncertain"
                        }
                        warnings += parsed.village.warnings
                        val stored = StoredProfile(
                            tag = tag,
                            displayName = existing?.displayName,
                            importedAtMillis = nowMillis,
                            parserVersion = parsed.village.parserVersion,
                            originalJson = parsed.village.originalJson,
                            village = parsed.village.normalized,
                            warnings = warnings,
                            // A fresh export already includes upgrades completed
                            // before the import, so progress counters reset;
                            // order and history survive. Malformed history stays
                            // visible but explicitly uncertain.
                            priorityOrder = existing?.priorityOrder ?: emptyList(),
                            history = existingHistory,
                            progress = WallProgress(uncertain = !historyValidation.valid),
                            baseline = if (needsBaselineAudit && existing != null) {
                                BaselineTransition(
                                    atMillis = nowMillis,
                                    previousImportedAtMillis = existing.importedAtMillis,
                                    previousExportTimestampMillis = existingExport,
                                    newExportTimestampMillis = arrivingExport,
                                    previousVerifiedUpgrades = previousVerified,
                                    previousHistorySize = existingHistory.size,
                                    reason = buildString {
                                        if (previousVerifiedTotal > 0) {
                                            append("$previousVerifiedTotal confirmed upgrade(s) reset by a deliberate re-import")
                                        }
                                        if (olderSnapshot) {
                                            if (isNotEmpty()) append("; ")
                                            append("older export $arrivingExport replaced $existingExport")
                                        }
                                    },
                                )
                            } else existing?.baseline,
                        )
                        val profiles = listOf(stored) + file.profiles.orEmpty().filter { it.tag != tag }
                        if (!writeLocked(file.copy(profiles = profiles))) {
                            ImportResult.Failure(listOf("could not save the imported village profile"))
                        } else {
                            reloadStateLocked()
                            ImportResult.Success(toUi(stored))
                        }
                    }
                }
            }
        }

    // --- selection / configuration -----------------------------------------------------

    /**
     * Selects one imported profile explicitly. An unknown tag is refused;
     * null clears the selection. Every selection resets verification.
     */
    suspend fun setActiveTag(tag: String?): SelectionResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = readLocked()
            val normalized = tag?.let(PlayerTags::normalize)
            if (normalized != null && file.profiles.orEmpty().none { it.tag == normalized }) {
                return@withLock SelectionResult.Failure("no imported profile matches $normalized")
            }
            if (!writeLocked(file.copy(activeTag = normalized))) {
                return@withLock SelectionResult.Failure("could not save the active profile selection")
            }
            reloadStateLocked(resetVerification = true, resetRuntime = true)
            if (normalized == null) {
                SelectionResult.Cleared
            } else {
                SelectionResult.Selected(normalized)
            }
        }
    }

    /** The active profile, or null when nothing is selected. */
    fun activeProfile(): VillageProfile? =
        _state.value.activeTag?.let { tag -> _state.value.profiles.firstOrNull { it.tag == tag } }

    /** Removes one optional saved profile. Deleting the active profile clears selection. */
    suspend fun deleteProfile(tag: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val normalized = PlayerTags.normalize(tag) ?: return@withLock false
            val file = readLocked()
            if (file.profiles.orEmpty().none { it.tag == normalized }) return@withLock false
            val profiles = file.profiles.orEmpty().filterNot { it.tag == normalized }
            val activeChanged = file.activeTag == normalized
            val activeTag = if (activeChanged) null else file.activeTag
            if (!writeLocked(file.copy(profiles = profiles, activeTag = activeTag))) {
                return@withLock false
            }
            reloadStateLocked(resetVerification = activeChanged, resetRuntime = activeChanged)
            true
        }
    }

    /**
     * Renames a profile's user-defined display name. The canonical player tag
     * remains the unique account key and is never changed by this operation.
     */
    suspend fun renameProfile(tag: String, displayName: String?): Boolean = withProfileLock(tag) {
        it.copy(displayName = displayName?.takeIf { it.isNotBlank() })
    }

    /**
     * Replaces a profile's imported JSON snapshot with new text. The canonical
     * player tag is re-derived from the new JSON: if it differs from the
     * existing tag the replace is refused (use import for a different account).
     * Priority order and upgrade history are preserved; progress resets.
     */
    suspend fun replaceProfileJson(tag: String, json: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val normalized = PlayerTags.normalize(tag) ?: return@withLock false
            val file = readLocked()
            val existing = file.profiles.orEmpty().firstOrNull { it.tag == normalized }
                ?: return@withLock false
            val size = json.toByteArray(StandardCharsets.UTF_8).size
            if (size > MAX_IMPORT_BYTES) {
                return@withLock false
            }
            when (val parsed = VillageExportParser.parse(json, nowMillis = System.currentTimeMillis())) {
                is VillageExportParser.Result.Failure -> return@withLock false
                is VillageExportParser.Result.Success -> {
                    val newTag = parsed.village.normalized.tag
                    if (newTag != normalized) {
                        // Same account only: a different tag means a different account.
                        return@withLock false
                    }
                    val historyValidation = WallInventoryMath.validateProgress(
                        WallProgress(),
                        existing.history.orEmpty(),
                    )
                    val warnings = mutableListOf<String>()
                    if (!historyValidation.valid) {
                        warnings += "saved upgrade history is malformed; it was preserved for audit " +
                            "but progress remains uncertain"
                    }
                    warnings += parsed.village.warnings
                    val updated = existing.copy(
                        importedAtMillis = System.currentTimeMillis(),
                        parserVersion = parsed.village.parserVersion,
                        originalJson = parsed.village.originalJson,
                        village = parsed.village.normalized,
                        warnings = warnings,
                        priorityOrder = existing.priorityOrder,
                        history = existing.history,
                        progress = WallProgress(uncertain = !historyValidation.valid),
                        // Replacing the source by an explicit edit is deliberate,
                        // but it still resets confirmed progress: keep an
                        // auditable record of what was reset.
                        baseline = if (
                            (existing.progress?.totalVerifiedUpgrades ?: 0) > 0 ||
                            parsed.village.normalized.exportTimestampMillis <
                            (existing.village?.exportTimestampMillis ?: 0L)
                        ) {
                            BaselineTransition(
                                atMillis = System.currentTimeMillis(),
                                previousImportedAtMillis = existing.importedAtMillis,
                                previousExportTimestampMillis = existing.village?.exportTimestampMillis ?: 0L,
                                newExportTimestampMillis = parsed.village.normalized.exportTimestampMillis,
                                previousVerifiedUpgrades = existing.progress?.verifiedUpgrades.orEmpty(),
                                previousHistorySize = existing.history.orEmpty().size,
                                reason = "source JSON replaced by an explicit edit",
                            )
                        } else existing.baseline,
                    )
                    val profiles = file.profiles.orEmpty().map {
                        if (it.tag == normalized) updated else it
                    }
                    val saved = writeLocked(file.copy(profiles = profiles))
                    if (saved) reloadStateLocked()
                    saved
                }
            }
        }
    }

    /**
     * Returns the verbatim original imported JSON for [tag], or null when the
     * profile is unknown. Used by the floating controller's export flow so an
     * account's snapshot can be saved or shared outside the app.
     */
    suspend fun exportProfile(tag: String): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val normalized = PlayerTags.normalize(tag) ?: return@withLock null
            val file = readLocked()
            file.profiles.orEmpty().firstOrNull { it.tag == normalized }?.originalJson
        }
    }

    /** Returns false when the tag is unknown or the update could not be persisted. */
    private suspend fun withProfileLock(
        tag: String,
        transform: (StoredProfile) -> StoredProfile,
    ): Boolean {
        val normalized = PlayerTags.normalize(tag) ?: return false
        return mutex.withLock {
            val saved = mutateProfileLocked(normalized, transform)
            if (saved) reloadStateLocked()
            saved
        }
    }

    /** Saves the per-profile level priority order. Levels outside the profile are ignored. */
    suspend fun setPriorityOrder(tag: String, order: List<Int>) = withContext(Dispatchers.IO) {
        withProfileLock(tag) { profile ->
            val village = profile.village ?: return@withProfileLock profile
            val progress = profile.progress ?: WallProgress()
            val available = WallInventoryMath.expectedAfterVerified(village, progress).counts.keys
            profile.copy(priorityOrder = order.filter { level -> level in available }.distinct())
        }
    }

    /**
     * Records an upgrade attempt result. [verification] carries the
     * verification verdict from `UpgradeVerification`.
     *
     * Only an executed, verified outcome may advance progress. Dry-run and
     * unverified records remain in history but never change expected
     * inventory. An executed, verified outcome that exceeds the imported
     * source inventory is rejected without changing either history or
     * progress.
     *
     * @return true when the record was persisted; false for an unknown
     *   profile, malformed persisted progress/history, impossible verified
     *   history or a persistence failure.
     */
    suspend fun recordUpgrade(
        tag: String,
        record: WallUpgradeRecord,
    ): Boolean = recordEvent(tag, record, automatedOnly = true)

    /**
     * Persists one upgrade event. Automated callers may not write a MANUAL
     * event: manual progress is only writable through
     * [confirmManualReconciliation], which requires a reviewable proposal.
     */
    private suspend fun recordEvent(
        tag: String,
        record: WallUpgradeRecord,
        automatedOnly: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (automatedOnly && record.source == UpgradeSource.MANUAL) {
                return@withLock false
            }
            val normalized = PlayerTags.normalize(tag) ?: return@withLock false
            val eventId = record.eventId?.trim()
            if (eventId.isNullOrEmpty()) {
                return@withLock false
            }
            // Replay protection covers the retained window and everything ever
            // accepted, even when MAX_HISTORY evicted older event ids.
            if (persistedEventIds.contains(eventId)) {
                return@withLock false
            }
            val file = readLocked()
            val stored = file.profiles.orEmpty().firstOrNull { it.tag == normalized }
                ?: return@withLock false
            val village = stored.village ?: return@withLock false
            val currentProgress = stored.progress ?: WallProgress()
            // Idempotency is checked before any counter moves. A replayed event
            // is a no-op; a replayed id carrying different evidence is refused.
            val existingEvent = stored.history.orEmpty().firstOrNull { it.eventId == eventId }
            if (existingEvent != null) {
                return@withLock false
            }
            val normalizedRecord = record.copy(eventId = eventId)
            val completeHistory = listOf(normalizedRecord) + stored.history.orEmpty()
            val validation = WallInventoryMath.validateProgress(currentProgress, completeHistory)
            val historyConsistent = WallInventoryMath
                .expectedAfterVerified(village, currentProgress)
                .historyConsistent
            if (!validation.valid || !historyConsistent) {
                return@withLock false
            }
            val advancesProgress = normalizedRecord.executed && normalizedRecord.isVerified
            if (
                advancesProgress &&
                !WallInventoryMath.canApplyVerifiedUpgrade(
                    village,
                    currentProgress,
                    normalizedRecord.fromLevel,
                    normalizedRecord.count,
                )
            ) {
                return@withLock false
            }

            val history = completeHistory.take(MAX_HISTORY)
            val progress = if (advancesProgress) {
                currentProgress.copy(
                    verifiedUpgrades = currentProgress.verifiedUpgrades
                        .plus(
                            normalizedRecord.fromLevel to
                                (currentProgress.verifiedUpgrades[normalizedRecord.fromLevel] ?: 0) +
                                normalizedRecord.count
                        ),
                    lastVerifiedAtMillis = normalizedRecord.atMillis,
                )
            } else {
                // A dry-run or unverified result leaves progress untouched —
                // the inventory cannot be trusted to have changed.
                currentProgress
            }
            val updated = stored.copy(history = history, progress = progress)
            val profiles = file.profiles.orEmpty().map {
                if (it.tag == normalized) updated else it
            }
            persistedEventIds.add(eventId)
            val saved = writeLocked(
                file.copy(
                    profiles = profiles,
                    consumedEventIds = (file.consumedEventIds.orEmpty() + eventId).distinct(),
                ),
            )
            if (saved) reloadStateLocked()
            saved
        }
    }

    /**
     * The current reviewable manual-upgrade proposal for [tag], if the latest
     * complete scan's difference is a single clean L→L+1 transfer.
     *
     * Nothing is mutated here: the proposal must be confirmed explicitly. An
     * ambiguous difference returns [ManualReconciliation.Result.Ambiguous] and
     * leaves the ledger untouched.
     */
    fun manualReconciliationProposal(tag: String?): ManualReconciliation.Result {
        val state = _state.value
        val normalized = PlayerTags.normalize(tag ?: state.activeTag ?: return
            ManualReconciliation.Result.None("no active profile selected"))
            ?: return ManualReconciliation.Result.None("invalid profile tag")
        if (normalized != state.activeTag) {
            return ManualReconciliation.Result.None("$normalized is not the active profile")
        }
        return ManualReconciliation.propose(state.runtime.reconciliation)
    }

    /**
     * Stores a user-confirmed manual reconciliation as a separate MANUAL event.
     *
     * The event advances the expected inventory by [ManualUpgradeProposal.count]
     * pieces at [ManualUpgradeProposal.fromLevel], is written atomically with its
     * event id, and is idempotent: confirming the same proposal twice is a
     * no-op. It is refused when the proposal belongs to another profile or when
     * the ledger cannot accept the pieces.
     */
    suspend fun confirmManualReconciliation(
        tag: String,
        proposal: ManualUpgradeProposal,
        atMillis: Long = System.currentTimeMillis(),
        eventId: String = proposal.eventId,
    ): Boolean = withContext(Dispatchers.IO) {
        val normalized = PlayerTags.normalize(tag) ?: return@withContext false
        val proposalTag = PlayerTags.normalize(proposal.villageTag) ?: return@withContext false
        if (normalized != proposalTag) return@withContext false
        if (proposal.count < 1) return@withContext false
        val record = WallUpgradeRecord(
            fromLevel = proposal.fromLevel,
            cost = 0L,
            currency = "unknown",
            atMillis = atMillis,
            verification = "verified: user-confirmed manual reconciliation " +
                "(${proposal.count} piece(s) from level ${proposal.fromLevel} to ${proposal.targetLevel})",
            executed = true,
            eventId = eventId,
            source = UpgradeSource.MANUAL,
            count = proposal.count,
        )
        recordEvent(normalized, record, automatedOnly = false)
    }

    /** Generated current-inventory snapshot JSON; the imported source is untouched. */
    suspend fun currentInventorySnapshot(
        tag: String,
        atMillis: Long = System.currentTimeMillis(),
    ): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val normalized = PlayerTags.normalize(tag) ?: return@withLock null
            val file = readLocked()
            val stored = file.profiles.orEmpty().firstOrNull { it.tag == normalized }
                ?: return@withLock null
            val village = stored.village ?: return@withLock null
            val snapshot = VillageInventorySnapshot.build(
                tag = stored.tag,
                originalJson = stored.originalJson,
                importedAtMillis = stored.importedAtMillis,
                village = village,
                progress = stored.progress ?: WallProgress(),
                history = stored.history.orEmpty(),
                generatedAtMillis = atMillis,
            )
            VillageInventorySnapshot.toJson(snapshot)
        }
    }

    /**
     * Marks reconciliation disagreement (live observations contradicting the
     * imported inventory, or an old export). Never mutates the original JSON;
     * only the progress flag flips so the planner can display uncertainty.
     */
    suspend fun markProgressUncertain(tag: String, uncertain: Boolean) = withContext(Dispatchers.IO) {
        withProfileLock(tag) { profile ->
            val progress = profile.progress ?: WallProgress()
            val validation = WallInventoryMath.validateProgress(progress, profile.history.orEmpty())
            val historyConsistent = profile.village?.let { village ->
                WallInventoryMath.expectedAfterVerified(village, progress).historyConsistent
            } == true
            profile.copy(
                progress = progress.copy(
                    uncertain = uncertain || !validation.valid || !historyConsistent,
                ),
            )
        }
    }

    // --- session verification ---------------------------------------------------------

    /** Applies one device OCR read to the selected profile's session verification. */
    suspend fun applyPlayerTagRead(
        read: PlayerTagRead,
        nowDetail: String = "",
    ): ProfileVerification = withContext(Dispatchers.IO) {
        mutex.withLock {
            val updated = applyTagRead(
                current = _state.value.verification,
                read = read,
                nowDetail = nowDetail,
            )
            _state.value = _state.value.copy(verification = updated)
            persistVerificationLocked(updated)
            recomputeRuntimeLocked(System.currentTimeMillis())
            updated
        }
    }

    /** Explicitly confirms an unreadable account after a tag-read attempt. */
    suspend fun manuallyConfirm(): ProfileVerification = withContext(Dispatchers.IO) {
        mutex.withLock {
            val updated = applyManualConfirm(_state.value.verification)
            _state.value = _state.value.copy(verification = updated)
            persistVerificationLocked(updated)
            recomputeRuntimeLocked(System.currentTimeMillis())
            updated
        }
    }

    // --- shared runtime state ----------------------------------------------------------

    /**
     * Starts a fresh live-scan session and invalidates any earlier scan.
     *
     * Call this immediately before the current read-only scanner starts. The
     * returned opaque token must be supplied with that scan's report. A
     * persisted or superseded report cannot pass the session and freshness
     * checks in [publishScan].
     */
    /**
     * Pins one wall level as the explicit target for the next read-only scan.
     * Only a level the imported inventory still holds is accepted; the count
     * defaults to the expected remaining pieces. This never touches progress,
     * history or the imported JSON, and it authorizes no tap.
     */
    suspend fun setExplicitTarget(
        level: Int,
        count: Int? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _state.value
            val profile = current.profiles.firstOrNull { it.tag == current.activeTag }
                ?: return@withLock false
            if (level <= 0) return@withLock false
            val expected = WallInventoryMath
                .expectedAfterVerified(profile.village, profile.progress)
                .counts[level] ?: return@withLock false
            _state.value = current.copy(
                runtime = current.runtime.copy(
                    explicitTarget = ExplicitTarget(
                        level = level,
                        count = (count ?: expected).coerceAtLeast(0),
                        selectedAtMillis = nowMillis,
                    ),
                    targetFollow = null,
                    reacquisition = null,
                    updatedAtMillis = nowMillis,
                )
            )
            true
        }
    }

    /** Removes the explicit target; the next scan is a priority scan again. */
    suspend fun clearExplicitTarget(
        nowMillis: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            _state.value = _state.value.copy(
                runtime = _state.value.runtime.copy(
                    explicitTarget = null,
                    targetFollow = null,
                    reacquisition = null,
                    updatedAtMillis = nowMillis,
                )
            )
        }
    }

    suspend fun beginLiveScanSession(
        nowMillis: Long = System.currentTimeMillis(),
    ): VillageLiveScanSession = withContext(Dispatchers.IO) {
        mutex.withLock {
            val session = VillageLiveScanSession(
                id = UUID.randomUUID().toString(),
                startedAtMillis = nowMillis,
            )
            liveScanSession = session
            acceptedScan = null
            liveReserves = reservesProvider()
            _state.value = _state.value.copy(
                runtime = VillagePlannerRuntime(
                    liveScanSession = session,
                    sessionSpend = UpgradeSessionSpendLedger(session.id),
                    // A target pinned before scanning survives the session start;
                    // everything derived from the previous scan does not.
                    explicitTarget = _state.value.runtime.explicitTarget,
                )
            )
            recomputeRuntimeLocked(nowMillis)
            session
        }
    }

    /**
     * Publishes the latest read-only wall scan into the shared flow. The
     * dashboard and floating controller derive reconciliation, priority and
     * refusal from this one state.
     *
     * The report is accepted only when it belongs to the repository's current
     * live-scan session, has a positive scan id and is fresh enough to be
     * current evidence. The accepted scan id and timestamp form a monotonic
     * watermark within the session, so an older report cannot roll back newer
     * evidence and a scan id cannot be reused with changed content. Rejected
     * reports never replace the shared scan.
     */
    suspend fun publishScan(
        session: VillageLiveScanSession,
        report: AutoWallsScanReport,
        selection: WallSelectionConfig = WallSelectionConfig(),
        nowMillis: Long = System.currentTimeMillis(),
    ): ScanPublishResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val currentSession = liveScanSession
            val watermark = acceptedScan?.takeIf { it.sessionId == currentSession?.id }
            val activeTag = _state.value.activeTag
            val reportTag = PlayerTags.normalize(report.profileTag)
            val rejection = when {
                currentSession == null || session.id != currentSession.id ->
                    "the live-scan session is missing or has been superseded"
                session.startedAtMillis != currentSession.startedAtMillis ->
                    "the live-scan session does not match the current session"
                activeTag == null ->
                    "select an imported village profile before publishing live scan evidence"
                // Account identity is a property of the report itself, not of the
                // caller: a scan that never recorded which account it read (or
                // recorded another one) cannot become this profile's evidence,
                // even though the repository knows the active tag.
                reportTag == null ->
                    "the live scan has no recorded account identity"
                reportTag != activeTag ->
                    "the live scan belongs to $reportTag, not the active profile $activeTag"
                report.scanId <= 0L ->
                    "the live scan has no positive scan id"
                report.at < session.startedAtMillis ->
                    "the report predates the current live-scan session"
                report.at > nowMillis + VillageExportParser.MAX_FUTURE_CLOCK_SKEW_MILLIS ->
                    "the report timestamp is too far in the future"
                report.at - session.startedAtMillis > MAX_LIVE_SCAN_AGE_MILLIS ->
                    "the report is too old for the current live-scan session"
                nowMillis - report.at > MAX_LIVE_SCAN_AGE_MILLIS ->
                    "the live scan is too old to be current evidence"
                watermark != null && report.scanId < watermark.scanId ->
                    "scan ${report.scanId} is older than accepted scan ${watermark.scanId}"
                watermark != null && report.scanId == watermark.scanId &&
                    (report != watermark.report || selection != watermark.selection) ->
                    "scan id ${report.scanId} was already accepted with different evidence"
                watermark != null && report.scanId > watermark.scanId && report.at < watermark.atMillis ->
                    "scan ${report.scanId} has an older timestamp than accepted scan ${watermark.scanId}"
                else -> null
            }
            if (rejection != null) {
                return@withLock ScanPublishResult.Rejected(rejection)
            }

            acceptedScan = AcceptedScan(
                sessionId = session.id,
                scanId = report.scanId,
                atMillis = report.at,
                report = report,
                selection = selection,
            )
            _state.value = _state.value.copy(
                runtime = _state.value.runtime.copy(
                    liveScanSession = session,
                    sessionSpend = _state.value.runtime.sessionSpend?.takeIf { it.id == session.id },
                    scanEvidence = VillageLiveScanEvidence(
                        session = session,
                        report = report,
                        selection = selection,
                    ),
                    targetFollow = report.target,
                )
            )
            recomputeRuntimeLocked(nowMillis)
            ScanPublishResult.Accepted(report.scanId)
        }
    }

    /** Clears session scan evidence without changing any persisted profile. */
    suspend fun clearPublishedScan() = withContext(Dispatchers.IO) {
        mutex.withLock {
            _state.value = _state.value.copy(
                runtime = _state.value.runtime.copy(
                    scanEvidence = null,
                    reconciliation = null,
                    plan = null,
                    authorization = null,
                    targetFollow = null,
                    reacquisition = null,
                    lastRefusal = null,
                    updatedAtMillis = System.currentTimeMillis(),
                )
            )
            recomputeRuntimeLocked(System.currentTimeMillis())
        }
    }

    /**
     * Publishes one dry-run target re-acquisition for the CURRENT live session
     * and scan.
     *
     * The result is bound to the accepted evidence: a re-acquisition computed
     * from a superseded session, a different scan, or another profile is
     * refused. It never authorizes a tap and never changes any persisted
     * profile; it only feeds diagnostics.
     *
     * @return true when stored, false when the evidence does not match.
     */
    suspend fun publishReacquisition(
        session: VillageLiveScanSession,
        result: ReacquisitionResult,
        target: TargetDescriptor? = null,
        follow: TargetFollowReport? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _state.value
            val evidence = current.runtime.scanEvidence ?: return@withLock false
            if (current.runtime.liveScanSession?.id != session.id) return@withLock false
            if (evidence.session.id != session.id) return@withLock false
            val activeTag = current.activeTag ?: return@withLock false
            if (PlayerTags.normalize(evidence.report.profileTag) != activeTag) return@withLock false

            val head = current.runtime.plan?.head
            val diagnostic = when (result) {
                is ReacquisitionResult.Acquired -> ReacquisitionDiagnostic(
                    sessionId = session.id,
                    scanId = evidence.report.scanId,
                    profileTag = activeTag,
                    atMillis = nowMillis,
                    acquired = true,
                    ready = result.ready,
                    level = result.candidate.level,
                    rowId = result.candidate.id,
                    rowCount = result.candidate.count,
                    price = result.candidate.price.takeIf { it > 0L },
                    currency = result.candidate.currency.takeIf {
                        it == "gold" || it == "elixir"
                    },
                    detail = result.detail,
                    blockers = result.blockers,
                    mode = target?.mode ?: follow?.mode,
                    discovery = follow?.status,
                    stoppedEarly = follow?.stoppedEarly == true,
                    viewport = follow?.viewport?.takeIf { it > 0 },
                    tapped = false,
                )
                is ReacquisitionResult.Aborted -> ReacquisitionDiagnostic(
                    sessionId = session.id,
                    scanId = evidence.report.scanId,
                    profileTag = activeTag,
                    atMillis = nowMillis,
                    acquired = false,
                    ready = false,
                    level = target?.level ?: head?.level,
                    rowId = target?.sourceRowId ?: head?.sourceCandidateId,
                    rowCount = target?.count ?: head?.sourceCount,
                    price = target?.price ?: head?.price,
                    currency = target?.currency ?: head?.currency,
                    detail = "target not re-acquired: ${result.reason}",
                    refusal = result.reason,
                    mode = target?.mode ?: follow?.mode,
                    discovery = follow?.status,
                    stoppedEarly = follow?.stoppedEarly == true,
                    viewport = follow?.viewport?.takeIf { it > 0 },
                    tapped = false,
                )
            }
            _state.value = current.copy(
                runtime = current.runtime.copy(
                    reacquisition = diagnostic,
                    updatedAtMillis = nowMillis,
                )
            )
            true
        }
    }

    // --- internals ---------------------------------------------------------------------

    private fun mutateProfileLocked(
        tag: String,
        transform: (StoredProfile) -> StoredProfile,
    ): Boolean {
        val file = readLocked()
        val current = file.profiles.orEmpty()
        if (current.none { it.tag == tag }) return false
        val profiles = current.map { if (it.tag == tag) transform(it) else it }
        return writeLocked(file.copy(profiles = profiles))
    }

    /**
     * Rebuilds the session verification label from the record persisted with
     * the active profile.
     *
     * Only the repository constructor restores it, so a restart keeps the user's
     * recorded verification while switching profiles still invalidates the
     * session (a stale scan can never authorize: authorization additionally
     * requires evidence published by the current live-scan session). A recorded
     * OCR match carries the profile's own tag because that is the tag the read
     * matched.
     */
    private fun restoredVerification(stored: StoredProfile): ProfileVerification {
        val state = stored.verificationState
            ?.let { name -> runCatching { ProfileVerification.State.valueOf(name) }.getOrNull() }
            ?: ProfileVerification.State.NONE
        val recorded = stored.verifiedAtMillis > 0L
        return ProfileVerification(
            activeTag = stored.tag,
            state = state,
            observedTag = if (state == ProfileVerification.State.VERIFIED_OCR) stored.tag else null,
            readAttempted = recorded && state != ProfileVerification.State.NONE,
            detail = stored.verificationDetail.orEmpty(),
        )
    }

    /** Writes the current verification verdict onto the active profile. */
    private fun persistVerificationLocked(verification: ProfileVerification) {
        val tag = verification.activeTag ?: return
        val file = readLocked()
        if (file.profiles.orEmpty().none { it.tag == tag }) return
        val verified = verification.state != ProfileVerification.State.NONE
        val profiles = file.profiles.orEmpty().map { profile ->
            if (profile.tag == tag) {
                profile.copy(
                    verificationState = verification.state.name,
                    verificationDetail = verification.detail,
                    verifiedAtMillis = if (verified) System.currentTimeMillis() else 0L,
                )
            } else {
                profile
            }
        }
        writeLocked(file.copy(profiles = profiles))
    }

    private fun reloadStateLocked(
        resetVerification: Boolean = false,
        resetRuntime: Boolean = false,
        restorePersistedVerification: Boolean = false,
    ) {
        val file = readLocked()
        val previous = _state.value
        val verification = when {
            restorePersistedVerification -> file.profiles.orEmpty()
                .firstOrNull { it.tag == file.activeTag }
                ?.let(::restoredVerification)
                ?: file.activeTag?.let(ProfileVerification::forProfile)
                ?: ProfileVerification(activeTag = null)
            resetVerification -> file.activeTag?.let(ProfileVerification::forProfile)
                ?: ProfileVerification(activeTag = null)
            previous.verification.activeTag != file.activeTag -> {
                file.activeTag?.let(ProfileVerification::forProfile)
                    ?: ProfileVerification(activeTag = null)
            }
            else -> previous.verification
        }
        if (resetRuntime) {
            liveScanSession = null
            acceptedScan = null
        }
        persistedEventIds.clear()
        file.consumedEventIds.orEmpty().forEach { persistedEventIds.add(it) }
        _state.value = State(
            profiles = file.profiles.orEmpty().map(::toUi),
            activeTag = file.activeTag,
            verification = verification,
            runtime = if (resetRuntime) VillagePlannerRuntime() else previous.runtime,
            loading = false,
        )
        loadedFromDisk = true
        recomputeRuntimeLocked(System.currentTimeMillis())
    }

    private fun recomputeRuntimeLocked(nowMillis: Long) {
        val current = _state.value
        val profile = current.profiles.firstOrNull { it.tag == current.activeTag }
        if (profile == null) {
            _state.value = current.copy(
                runtime = current.runtime.copy(
                    reconciliation = null,
                    plan = null,
                    authorization = null,
                    lastRefusal = profileRefusalReason(current.activeTag),
                    updatedAtMillis = nowMillis,
                )
            )
            return
        }

        val evidence = current.runtime.scanEvidence
        val scan = evidence?.report
        val liveScanSessionId = evidence?.session?.id.orEmpty()
        val affordability = scan?.let {
            WallAffordability(
                goldBalance = it.goldBalance,
                elixirBalance = it.elixirBalance,
                goldStale = it.goldStale,
                elixirStale = it.elixirStale,
                goldReserve = liveReserves.goldReserve,
                elixirReserve = liveReserves.elixirReserve,
            )
        }
        val plan = WallPriorityQueue.plan(
            village = profile.village,
            progress = profile.progress,
            scanRows = scan?.candidates.orEmpty(),
            selection = evidence?.selection ?: WallSelectionConfig(),
            scanId = scan?.scanId ?: 0L,
            sessionId = liveScanSessionId,
            preferredLevels = profile.priorityOrder,
            affordability = affordability,
        ).let { base ->
            if (scan?.target != null && !scan.bottomReached) {
                base.copy(
                    notes = base.notes + "target-following stopped before the bottom; this priority " +
                        "plan is a local view, not a globally verified choice"
                )
            } else {
                base
            }
        }
        val reconciliation = scan?.let {
            WallReconciliation.reconcile(
                village = profile.village,
                progress = profile.progress,
                scanRows = it.candidates,
                importedAtMillis = profile.importedAtMillis,
                nowMillis = nowMillis,
                scanComplete = it.bottomReached,
                villageTag = profile.tag,
                scanId = it.scanId,
                sessionId = liveScanSessionId,
            )
        }
        val candidate = plan.head?.sourceCandidateId?.let { id ->
            scan?.candidates?.firstOrNull { it.id == id }
        } ?: scan?.selected
        val authorization = if (evidence != null && candidate != null) {
            WallUpgradeAuthorization.authorize(
                UpgradeAuthorizationRequest(
                    evidence = evidence,
                    profileId = profile.tag,
                    candidate = candidate,
                    plan = plan,
                    reconciliation = reconciliation,
                    verification = current.verification,
                    sessionProfileTag = profile.tag,
                    buildersConfirmed = false,
                    tappingEnabled = scan?.allowTapping ?: false,
                    sessionSpend = current.runtime.sessionSpend,
                    upgradeEventId = "planned:${scan?.scanId ?: 0L}:${plan.head?.sourceCandidateId ?: "none"}",
                    preferredLevels = profile.priorityOrder.orEmpty(),
                    reserves = liveReserves,
                    observedAtMillis = nowMillis,
                )
            )
        } else null

        val refusal = profileRefusalReason(current.activeTag)
            ?: if (profile.progress.uncertain) {
                "profile progress is uncertain; reconcile the imported snapshot before planning"
            } else {
                null
            }
            ?: reconciliationRefusal(reconciliation)
            ?: authorization?.blockReason
            ?: if (scan == null) {
                "no live scan; imported JSON is not live evidence"
            } else {
                null
            }

        _state.value = current.copy(
            runtime = current.runtime.copy(
                reconciliation = reconciliation,
                plan = plan,
                authorization = authorization,
                lastRefusal = refusal,
                updatedAtMillis = nowMillis,
            )
        )
    }

    private fun reconciliationRefusal(reconciliation: VillageReconciliation?): String? = when {
        reconciliation == null -> null
        reconciliation.staleImport -> "imported export is stale; re-import before planning"
        !reconciliation.coverageComplete -> "scan coverage is incomplete; the wall list was not fully observed"
        reconciliation.profileProgressUncertain -> "persisted profile progress is uncertain; re-import before planning"
        !reconciliation.historyConsistent -> "verified upgrade history exceeds the imported inventory"
        reconciliation.uncertain -> "live wall inventory disagrees with the imported profile"
        else -> null
    }

    private fun toUi(stored: StoredProfile): VillageProfile = VillageProfile(
        tag = stored.tag,
        displayName = stored.displayName,
        importedAtMillis = stored.importedAtMillis,
        parserVersion = stored.parserVersion,
        originalJson = stored.originalJson,
        village = requireNotNull(stored.village) { "stored profile ${stored.tag} has no village payload" },
        warnings = stored.warnings.orEmpty(),
        priorityOrder = stored.priorityOrder.orEmpty(),
        history = stored.history.orEmpty(),
        progress = stored.progress ?: WallProgress(),
        verificationState = stored.verificationState
            ?.let { name -> runCatching { ProfileVerification.State.valueOf(name) }.getOrNull() }
            ?: ProfileVerification.State.NONE,
        verificationDetail = stored.verificationDetail.orEmpty(),
        verifiedAtMillis = stored.verifiedAtMillis.coerceAtLeast(0L),
    )

    private fun file(): File = File(dir, FILE_NAME)

    private fun readLocked(): StoredFile {
        val f = file()
        if (!f.exists()) return StoredFile()
        val text = try {
            f.readText()
        } catch (e: Exception) {
            quarantineLocked(f)
            return StoredFile()
        }
        return try {
            val stored = gson.fromJson(text, StoredFile::class.java)
            when {
                stored == null -> StoredFile()
                stored.schemaVersion > SCHEMA_VERSION -> {
                    // A newer app version wrote this file; never overwrite its data.
                    quarantineLocked(f)
                    StoredFile()
                }
                else -> {
                    val migrated = migrateStoredFile(stored)
                    if (stored.schemaVersion < SCHEMA_VERSION) {
                        // Records this schema cannot represent (no village payload,
                        // unusable tag) are dropped from the in-memory state. Count
                        // them first so the v1 bytes are never rewritten away.
                        val unrepresentable = stored.profiles.orEmpty().count { raw ->
                            PlayerTags.normalize(raw.tag) == null || raw.village == null
                        }
                        migrateFileLocked(text, migrated, unrepresentable)
                    }
                    migrated
                }
            }
        } catch (e: Exception) {
            quarantineLocked(f)
            StoredFile()
        }
    }

    /**
     * Normalizes data written by an earlier parser/repository version before
     * it reaches the UI. The original JSON text is never rewritten here; only
     * the lookup key and the normalized model are canonicalized.
     */
    private fun migrateStoredFile(stored: StoredFile): StoredFile {
        val byCanonicalTag = linkedMapOf<String, StoredProfile>()
        for (raw in stored.profiles.orEmpty()) {
            val profile = migrateStoredProfile(raw) ?: continue
            val previous = byCanonicalTag[profile.tag]
            if (previous == null || profile.importedAtMillis >= previous.importedAtMillis) {
                byCanonicalTag[profile.tag] = profile
            }
        }
        val profiles = byCanonicalTag.values.sortedByDescending { it.importedAtMillis }
        val activeTag = PlayerTags.normalize(stored.activeTag)
            ?.takeIf { tag -> profiles.any { it.tag == tag } }
        return StoredFile(
            schemaVersion = stored.schemaVersion,
            profiles = profiles,
            activeTag = activeTag,
            consumedEventIds = stored.consumedEventIds.orEmpty(),
        )
    }

    private fun migrateStoredProfile(raw: StoredProfile): StoredProfile? {
        val canonicalTag = PlayerTags.normalize(raw.tag) ?: return null
        val village = raw.village ?: return null
        // Legacy history may predate event ids and may already be structurally
        // malformed. Migration must not run malformed records through a
        // constructor invariant; validation marks unknown event ids uncertain.
        val history = raw.history.orEmpty()
        val storedProgress = raw.progress ?: WallProgress()
        val validation = WallInventoryMath.validateProgress(storedProgress, history)
        val historyConsistent = WallInventoryMath
            .expectedAfterVerified(village, storedProgress)
            .historyConsistent
        val progress = storedProgress.copy(
            uncertain = storedProgress.uncertain || !validation.valid || !historyConsistent,
        )
        return raw.copy(
            tag = canonicalTag,
            village = village.copy(tag = canonicalTag),
            warnings = raw.warnings.orEmpty(),
            priorityOrder = raw.priorityOrder.orEmpty(),
            history = history,
            progress = progress,
        )
    }

    /**
     * Preserves the pre-migration bytes once, then rewrites the file in the
     * current schema. A failed backup or write leaves the original file intact;
     * the next read retries the migration.
     */
    private fun migrateFileLocked(
        originalText: String,
        migrated: StoredFile,
        unrepresentable: Int,
    ) {
        try {
            val backup = File(dir, "$FILE_NAME.$BACKUP_SUFFIX")
            if (!backup.exists()) backup.writeText(originalText)
        } catch (e: Exception) {
            // The backup is a convenience copy; migration still proceeds.
        }
        if (unrepresentable > 0) {
            // Rewriting would silently drop those records from disk, so keep the
            // original v1 file untouched and preserve a second copy for later
            // recovery. The file is re-evaluated (read-only) on each launch.
            try {
                val preserved = File(dir, "$FILE_NAME.$UNREPRESENTABLE_SUFFIX")
                if (!preserved.exists()) preserved.writeText(originalText)
            } catch (e: Exception) {
                // The untouched original is still the recovery copy.
            }
            return
        }
        writeLocked(migrated.copy(schemaVersion = SCHEMA_VERSION))
    }

    private fun writeLocked(file: StoredFile): Boolean {
        val f = file()
        val current = file.copy(schemaVersion = SCHEMA_VERSION)
        return try {
            dir.mkdirs()
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(gson.toJson(current))
            if (!tmp.renameTo(f)) {
                // Rename can fail across some file systems; fall back to a
                // direct write rather than losing the update.
                f.writeText(gson.toJson(current))
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            // Persistence failures are reported to callers that need them.
            false
        }
    }

    private fun quarantineLocked(f: File) {
        try {
            f.renameTo(File(dir, "$FILE_NAME.corrupt-${System.currentTimeMillis()}"))
        } catch (e: Exception) {
            // Best effort; original file stays readable for manual recovery.
        }
    }
}
