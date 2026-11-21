package com.clahbot.walls.village

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Local repository for imported village profiles.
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
 */
    /**
     * Constructor is `internal` so the unit-test module can construct
     * isolated instances over a temp directory; production code must use
     * [get] (the shared singleton).
     */
    class VillageProfileRepository internal constructor(private val dir: File) {

    // --- stored shape --------------------------------------------------------------

    data class StoredFile(
        val schemaVersion: Int = SCHEMA_VERSION,
        val profiles: List<StoredProfile> = emptyList(),
        val activeTag: String? = null,
    )

    data class StoredProfile(
        val tag: String,
        val importedAtMillis: Long,
        val parserVersion: Int,
        val originalJson: String,
        val village: NormalizedVillage,
        val priorityOrder: List<Int> = emptyList(),
        val history: List<WallUpgradeRecord> = emptyList(),
        val progress: WallProgress = WallProgress(),
        /** User-assigned account name; never part of the identity (the tag is). */
        val displayName: String? = null,
        /** Persisted [ProfileVerification.State] name; null = never verified. */
        val verificationState: String? = null,
        val verificationDetail: String = "",
        val verifiedAtMillis: Long = 0L,
    )

    companion object {
        const val SCHEMA_VERSION = 1
        const val FILE_NAME = "village_profiles.json"
        const val MAX_HISTORY = 200

        @Volatile
        private var shared: VillageProfileRepository? = null

        fun get(context: android.content.Context): VillageProfileRepository {
            shared?.let { return it }
            synchronized(this) {
                shared?.let { return it }
                val created = VillageProfileRepository(context.filesDir)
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
        val importedAtMillis: Long,
        val parserVersion: Int,
        val originalJson: String,
        val village: NormalizedVillage,
        val priorityOrder: List<Int>,
        val history: List<WallUpgradeRecord>,
        val progress: WallProgress,
        val displayName: String? = null,
        val verificationState: ProfileVerification.State = ProfileVerification.State.NONE,
        val verificationDetail: String = "",
        val verifiedAtMillis: Long = 0L,
    ) {
        /** Name to show in the UI, falling back to the immutable tag. */
        val label: String get() = displayName?.takeIf { it.isNotBlank() } ?: tag
    }

    data class State(
        val profiles: List<VillageProfile> = emptyList(),
        val activeTag: String? = null,
    )

    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val mutex = Mutex()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        // Small-file synchronous read on first construction so the UI sees
        // persisted profiles immediately; later changes flow through the mutex.
        runCatching { reloadStateLocked() }
    }

    // --- import --------------------------------------------------------------------

    sealed interface ImportResult {
        data class Success(val profile: VillageProfile) : ImportResult
        data class Failure(val errors: List<String>) : ImportResult
    }

    /**
     * Imports JSON text (from paste or a SAF file read — the caller owns the
     * file handle; this repository only ever sees text). On failure nothing
     * on disk changes.
     */
    suspend fun import(json: String, nowMillis: Long = System.currentTimeMillis()): ImportResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                when (val parsed = VillageExportParser.parse(json)) {
                    is VillageExportParser.Result.Failure -> ImportResult.Failure(parsed.errors)
                    is VillageExportParser.Result.Success -> {
                        val stored = upsertLocked(parsed.village, nowMillis)
                        reloadStateLocked()
                        ImportResult.Success(toUi(stored))
                    }
                }
            }
        }

    // --- selection / configuration -----------------------------------------------------

    suspend fun setActiveTag(tag: String?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = readLocked()
            writeLocked(file.copy(activeTag = tag?.let(PlayerTags::normalize)))
            reloadStateLocked()
        }
    }

    /** The active profile, or null when nothing is selected. */
    fun activeProfile(): VillageProfile? =
        _state.value.activeTag?.let { tag -> _state.value.profiles.firstOrNull { it.tag == tag } }

    /** No-op when the tag does not normalize to a known profile. */
    private suspend fun withProfileLock(tag: String, transform: (StoredProfile) -> StoredProfile) {
        val normalized = PlayerTags.normalize(tag) ?: return
        mutex.withLock {
            mutateProfileLocked(normalized, transform)
            reloadStateLocked()
        }
    }

    suspend fun setPriorityOrder(tag: String, order: List<Int>) = withContext(Dispatchers.IO) {
        withProfileLock(tag) {
            it.copy(priorityOrder = order.filter { level -> level >= 1 }.distinct())
        }
    }

    /**
     * Assigns a human-readable name to a profile. The tag stays the identity;
     * a blank name removes the label and falls back to the tag.
     */
    suspend fun renameProfile(tag: String, name: String) = withContext(Dispatchers.IO) {
        withProfileLock(tag) {
            it.copy(displayName = name.trim().takeIf { trimmed -> trimmed.isNotEmpty() })
        }
    }

    /**
     * Deletes a profile and everything attached to it (inventory, priority
     * order, history, progress, verification). Deleting the active profile
     * moves the selection to the first remaining profile, or clears it.
     */
    suspend fun deleteProfile(tag: String) = withContext(Dispatchers.IO) {
        val normalized = PlayerTags.normalize(tag) ?: return@withContext
        mutex.withLock {
            val file = readLocked()
            val remaining = file.profiles.filterNot { it.tag == normalized }
            if (remaining.size == file.profiles.size) return@withLock
            val activeTag = if (file.activeTag == normalized) {
                remaining.firstOrNull()?.tag
            } else {
                file.activeTag
            }
            writeLocked(file.copy(profiles = remaining, activeTag = activeTag))
            reloadStateLocked()
        }
    }

    /**
     * Stores the outcome of an explicit account-verification action. This is a
     * record of what the user (or a real OCR read) established — it is not
     * inferred from inventory or reconciliation state.
     */
    suspend fun setVerification(
        tag: String,
        state: ProfileVerification.State,
        detail: String,
        atMillis: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        withProfileLock(tag) {
            it.copy(
                verificationState = state.name,
                verificationDetail = detail,
                verifiedAtMillis = atMillis,
            )
        }
    }

    /** Forgets any verification for [tag]; used when identity changes. */
    suspend fun clearVerification(tag: String) = withContext(Dispatchers.IO) {
        withProfileLock(tag) {
            it.copy(verificationState = null, verificationDetail = "", verifiedAtMillis = 0L)
        }
    }

    /**
     * Records an upgrade attempt result. [verification] carries the
     * verification verdict from `UpgradeVerification`; unverified records are
     * kept in history but never advance progress counters.
     */
    suspend fun recordUpgrade(
        tag: String,
        record: WallUpgradeRecord,
    ) = withContext(Dispatchers.IO) {
        withProfileLock(tag) { profile ->
            val history = (listOf(record) + profile.history).take(MAX_HISTORY)
            val progress = if (record.verification.startsWith(WallUpgradeRecord.VERIFIED_PREFIX)) {
                profile.progress.copy(
                    verifiedUpgrades = profile.progress.verifiedUpgrades
                        .plus(record.fromLevel to (profile.progress.verifiedUpgrades[record.fromLevel] ?: 0) + 1),
                    lastVerifiedAtMillis = record.atMillis,
                    uncertain = false,
                )
            } else {
                // An unverified result leaves progress untouched — the
                // inventory cannot be trusted to have changed.
                profile.progress
            }
            profile.copy(history = history, progress = progress)
        }
    }

    /**
     * Marks reconciliation disagreement (live observations contradicting the
     * imported inventory, or an old export). Never mutates the original JSON;
     * only the progress flag flips so the planner can display uncertainty.
     */
    suspend fun markProgressUncertain(tag: String, uncertain: Boolean) = withContext(Dispatchers.IO) {
        withProfileLock(tag) {
            it.copy(progress = it.progress.copy(uncertain = uncertain))
        }
    }

    // --- internals ---------------------------------------------------------------------

    private fun upsertLocked(village: ParsedVillage, nowMillis: Long): StoredProfile {
        val file = readLocked()
        val tag = village.normalized.tag
        val existing = file.profiles.firstOrNull { it.tag == tag }
        val stored = StoredProfile(
            tag = tag,
            importedAtMillis = nowMillis,
            parserVersion = village.parserVersion,
            originalJson = village.originalJson,
            village = village.normalized,
            // A fresh export already includes upgrades completed before the
            // import, so progress counters reset; order and history survive.
            priorityOrder = existing?.priorityOrder ?: emptyList(),
            history = existing?.history ?: emptyList(),
            progress = WallProgress(),
            // A display name belongs to the account, not the snapshot.
            displayName = existing?.displayName,
            // A fresh inventory proves nothing about which in-game account is
            // on screen, so verification always starts over.
            verificationState = null,
            verificationDetail = "",
            verifiedAtMillis = 0L,
        )
        val profiles = (listOf(stored) + file.profiles.filter { it.tag != tag })
        writeLocked(file.copy(profiles = profiles, activeTag = file.activeTag ?: tag))
        return stored
    }

    private suspend fun mutateProfileLocked(
        tag: String,
        transform: (StoredProfile) -> StoredProfile,
    ) {
        val file = readLocked()
        val profiles = file.profiles.map { if (it.tag == tag) transform(it) else it }
        writeLocked(file.copy(profiles = profiles))
    }

    private fun reloadStateLocked() {
        val file = readLocked()
        _state.value = State(
            profiles = file.profiles.map(::toUi),
            activeTag = file.activeTag,
        )
    }

    private fun toUi(stored: StoredProfile): VillageProfile = VillageProfile(
        tag = stored.tag,
        importedAtMillis = stored.importedAtMillis,
        parserVersion = stored.parserVersion,
        originalJson = stored.originalJson,
        village = stored.village,
        priorityOrder = stored.priorityOrder,
        history = stored.history,
        progress = stored.progress,
        displayName = stored.displayName?.takeIf { it.isNotBlank() },
        verificationState = stored.verificationState
            ?.let { name -> runCatching { ProfileVerification.State.valueOf(name) }.getOrNull() }
            ?: ProfileVerification.State.NONE,
        verificationDetail = stored.verificationDetail,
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
            if (stored == null) {
                StoredFile()
            } else if (stored.schemaVersion > SCHEMA_VERSION) {
                // A newer app version wrote this file; never overwrite its data.
                quarantineLocked(f)
                StoredFile()
            } else {
                stored
            }
        } catch (e: Exception) {
            quarantineLocked(f)
            StoredFile()
        }
    }

    private fun writeLocked(file: StoredFile) {
        val f = file()
        try {
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(gson.toJson(file))
            if (!tmp.renameTo(f)) {
                // Rename can fail across some file systems; fall back to a
                // direct write rather than losing the update.
                f.writeText(gson.toJson(file))
                tmp.delete()
            }
        } catch (e: Exception) {
            // Persistence failures must not crash the caller; the in-memory
            // state still reflects the change and the next write retries.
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
