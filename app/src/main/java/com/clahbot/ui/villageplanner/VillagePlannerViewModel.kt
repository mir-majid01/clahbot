package com.clahbot.ui.villageplanner

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.clahbot.walls.AutoWallsRepository
import com.clahbot.walls.village.PlannerScanEvidence
import com.clahbot.walls.village.PlayerTags
import com.clahbot.walls.village.ProfileVerification
import com.clahbot.walls.village.VillageExportParser
import com.clahbot.walls.village.VillageProfileRepository
import com.clahbot.walls.village.VillageProfileRepository.VillageProfile
import com.clahbot.walls.village.VillageReconciliation
import com.clahbot.walls.village.WallInventoryMath
import com.clahbot.walls.village.WallPriorityQueue
import com.clahbot.walls.village.WallQueuePlan
import com.clahbot.walls.village.WallReconciliation
import com.clahbot.walls.village.applyManualConfirm
import com.clahbot.walls.village.label
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * State holder for the Village Planner.
 *
 * The planner is deliberately a *consumer*: it never scans, taps, scrolls or
 * verifies the account by itself. It reads the one shared profile repository
 * and the one shared scan repository, then decides — with
 * [PlannerScanEvidence] — whether that scan may be applied to the active
 * profile. When any identity/completeness/freshness fact is missing, the plan
 * is withheld and the reason is shown instead of a stale or foreign plan.
 */
class VillagePlannerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = VillageProfileRepository.get(application)
    private val scanRepository = AutoWallsRepository.get(application)

    /** One row of the inventory/queue table. Prices are observed, never inferred. */
    data class InventoryRow(
        val level: Int,
        val targetLevel: Int,
        val remaining: Int,
        val price: Long?,
        val currency: String?,
        val eligible: Boolean,
        val reasons: List<String>,
    )

    data class PlannerMessage(val text: String, val isError: Boolean = false)

    data class UiState(
        val profiles: List<VillageProfile> = emptyList(),
        val activeTag: String? = null,
        val activeProfile: VillageProfile? = null,
        val verification: ProfileVerification? = null,
        val evidence: PlannerScanEvidence? = null,
        val scanAgeLabel: String = "",
        val plan: WallQueuePlan? = null,
        val reconciliation: VillageReconciliation? = null,
        val inventory: List<InventoryRow> = emptyList(),
        val planRefusal: String? = null,
        val isLoading: Boolean = false,
        val message: PlannerMessage? = null,
    )

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    init {
        refresh()
    }

    // ---- reading state ----------------------------------------------------

    /**
     * Re-reads profiles, verification, the stored scan and the derived plan.
     * Called on creation, on screen resume, and after every mutation.
     */
    fun refresh() {
        val now = System.currentTimeMillis()
        val state = repository.state.value
        val active = state.profiles.firstOrNull { it.tag == state.activeTag }
        val report = scanRepository.loadScan()
        val evidence = report?.let(PlannerScanEvidence::from)
        val verification = verificationFor(active, evidence)

        // One gate for everything derived from the scan: identity, completeness
        // and freshness. A foreign, incomplete or stale scan contributes no rows,
        // no prices and no reconciliation coverage — not even partial ones.
        val evidenceAccepted =
            active != null && evidence != null && evidence.authorizesPlan(active.tag, now)
        val rows = if (evidenceAccepted) report?.candidates.orEmpty() else emptyList()

        val plan = if (active != null && evidenceAccepted) {
            WallPriorityQueue.plan(
                village = active.village,
                progress = active.progress,
                scanRows = rows,
                scanId = report?.scanId ?: 0L,
                preferredLevels = active.priorityOrder,
            )
        } else {
            null
        }

        val reconciliation = if (active != null) {
            WallReconciliation.reconcile(
                village = active.village,
                progress = active.progress,
                scanRows = rows,
                importedAtMillis = active.importedAtMillis,
                nowMillis = now,
                // A foreign or incomplete scan is never treated as coverage.
                scanComplete = evidenceAccepted && evidence?.isComplete == true,
            )
        } else {
            null
        }

        val refusal = when {
            active == null -> "No profile selected. Import or select an account first."
            evidence == null ->
                "No scan recorded. Open Buildings & Heroes in Clash and tap Scan screen in the controller."
            else -> evidence.refusalReason(active.tag, now)
        }

        _ui.update { current ->
            current.copy(
                profiles = state.profiles,
                activeTag = state.activeTag,
                activeProfile = active,
                verification = verification,
                evidence = evidence,
                scanAgeLabel = evidence?.let {
                    PlannerScanEvidence.ageLabel(it.atMillis, now)
                } ?: "",
                plan = plan,
                reconciliation = reconciliation,
                inventory = inventoryFor(active, plan),
                planRefusal = refusal,
            )
        }
    }

    private fun inventoryFor(active: VillageProfile?, plan: WallQueuePlan?): List<InventoryRow> {
        if (plan != null) {
            return plan.items.map { item ->
                InventoryRow(
                    level = item.level,
                    targetLevel = item.targetLevel,
                    remaining = item.remaining,
                    price = item.price,
                    currency = item.currency,
                    eligible = item.eligible,
                    reasons = item.reasons,
                )
            }
        }
        if (active == null) return emptyList()
        // Without a matching scan the inventory counts are still known from the
        // export; prices are not, so nothing is eligible.
        return WallInventoryMath.expectedAfterVerified(active.village, active.progress)
            .counts
            .toSortedMap()
            .map { (level, remaining) ->
                InventoryRow(
                    level = level,
                    targetLevel = level + 1,
                    remaining = remaining,
                    price = null,
                    currency = null,
                    eligible = false,
                    reasons = listOf("no matching scan row: price and currency are unknown"),
                )
            }
    }

    /**
     * Verification is never inferred from inventory or reconciliation state.
     * It comes from a stored explicit action, with one hard override: a scan
     * that names a different account is a mismatch no stored state can hide.
     */
    private fun verificationFor(
        active: VillageProfile?,
        evidence: PlannerScanEvidence?,
    ): ProfileVerification? {
        if (active == null) return null
        val stored = ProfileVerification(
            activeTag = active.tag,
            state = active.verificationState,
            detail = active.verificationDetail.ifBlank {
                when (active.verificationState) {
                    ProfileVerification.State.NONE -> "not confirmed on this device"
                    ProfileVerification.State.VERIFIED_OCR -> "on-screen tag matched this profile"
                    ProfileVerification.State.VERIFIED_MANUAL -> "manually confirmed; tag not machine-read"
                    ProfileVerification.State.MISMATCH -> "the observed account does not match"
                }
            },
        )
        val scanTag = evidence?.profileTag?.let(PlayerTags::normalize)
        return if (scanTag != null && scanTag != active.tag) {
            stored.copy(
                state = ProfileVerification.State.MISMATCH,
                observedTag = scanTag,
                detail = "the latest scan was taken on $scanTag, but the active profile is ${active.tag}",
            )
        } else {
            stored
        }
    }

    /** True only when stored verification authorizes reading the active account. */
    fun verified(ui: UiState = _ui.value): Boolean =
        ui.verification?.authorizesSession == true

    // ---- verification -----------------------------------------------------

    /**
     * Records an explicit manual confirmation. There is no on-device tag OCR
     * reader in this build, so this is the only confirmation path; it is
     * labelled as manual everywhere and can never override a detected mismatch.
     */
    fun confirmAccountManually() {
        val profile = _ui.value.activeProfile ?: return
        val current = _ui.value.verification ?: return
        if (current.state == ProfileVerification.State.MISMATCH) {
            showError("This is not the account in the latest scan. Select the matching profile first.")
            return
        }
        val next = applyManualConfirm(current)
        viewModelScope.launch {
            repository.setVerification(profile.tag, next.state, next.detail)
            refresh()
            showMessage("Account ${profile.tag} confirmed manually (tag not machine-read).")
        }
    }

    fun resetVerification() {
        val profile = _ui.value.activeProfile ?: return
        viewModelScope.launch {
            repository.clearVerification(profile.tag)
            refresh()
            showMessage("Verification cleared for ${profile.tag}.")
        }
    }

    // ---- profile mutations ------------------------------------------------

    fun selectProfile(tag: String) {
        viewModelScope.launch {
            repository.setActiveTag(tag)
            refresh()
        }
    }

    fun renameProfile(tag: String, name: String) {
        viewModelScope.launch {
            repository.renameProfile(tag, name)
            refresh()
            showMessage(if (name.isBlank()) "Name cleared for $tag." else "Renamed $tag to ${name.trim()}.")
        }
    }

    fun deleteProfile(tag: String) {
        viewModelScope.launch {
            repository.deleteProfile(tag)
            refresh()
            showMessage("Deleted $tag and its imported inventory.")
        }
    }

    fun setPriorityOrder(tag: String, order: List<Int>) {
        viewModelScope.launch {
            repository.setPriorityOrder(tag, order)
            refresh()
            showMessage(
                if (order.isEmpty()) "Priority cleared for $tag."
                else "Priority for $tag: ${order.joinToString(" → ") { "L$it" }}."
            )
        }
    }

    // ---- import -----------------------------------------------------------

    fun importJson(json: String) {
        viewModelScope.launch {
            _ui.update { it.copy(isLoading = true, message = null) }
            val result = runCatching {
                withContext(Dispatchers.Default) { repository.import(json) }
            }
            result.onSuccess { imported ->
                when (imported) {
                    is VillageProfileRepository.ImportResult.Success -> {
                        repository.setActiveTag(imported.profile.tag)
                        refresh()
                        _ui.update {
                            it.copy(
                                isLoading = false,
                                message = PlannerMessage(
                                    "Imported ${imported.profile.tag} " +
                                        "(TH${imported.profile.village.townHallLevel ?: "?"}, " +
                                        "${imported.profile.village.totalWallCount} walls)."
                                ),
                            )
                        }
                    }
                    is VillageProfileRepository.ImportResult.Failure -> {
                        _ui.update {
                            it.copy(
                                isLoading = false,
                                message = PlannerMessage(
                                    "Import failed: ${imported.errors.joinToString(" ")}",
                                    isError = true,
                                ),
                            )
                        }
                    }
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        isLoading = false,
                        message = PlannerMessage(
                            "Import failed: ${error.message ?: error.javaClass.simpleName}",
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    /** Reads a user-picked JSON document (SAF) with a hard size cap. */
    fun importFromUri(uri: Uri) {
        viewModelScope.launch {
            _ui.update { it.copy(isLoading = true, message = null) }
            val text = runCatching {
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    val stream = resolver.openInputStream(uri)
                        ?: throw IllegalArgumentException("The selected file could not be opened")
                    stream.use { input ->
                        val bytes = input.readBytes()
                        if (bytes.size > MAX_IMPORT_BYTES) {
                            throw IllegalArgumentException("File is larger than 2 MB")
                        }
                        bytes.toString(Charsets.UTF_8)
                    }
                }
            }
            text.onSuccess { importJson(it) }.onFailure { error ->
                _ui.update {
                    it.copy(
                        isLoading = false,
                        message = PlannerMessage(
                            "Could not read the file: ${error.message ?: error.javaClass.simpleName}",
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Replaces the stored JSON for an existing tag. A document that parses to a
     * different player tag is refused, so editing can never silently retarget
     * another account.
     */
    fun replaceProfile(tag: String, json: String) {
        viewModelScope.launch {
            _ui.update { it.copy(isLoading = true, message = null) }
            val parsed = runCatching {
                withContext(Dispatchers.Default) { VillageExportParser.parse(json) }
            }
            parsed.onSuccess { result ->
                when (result) {
                    is VillageExportParser.Result.Failure -> {
                        _ui.update {
                            it.copy(
                                isLoading = false,
                                message = PlannerMessage(
                                    "JSON is invalid: ${result.errors.joinToString(" ")}",
                                    isError = true,
                                ),
                            )
                        }
                    }
                    is VillageExportParser.Result.Success -> {
                        val parsedTag = result.village.normalized.tag
                        if (parsedTag != tag) {
                            _ui.update {
                                it.copy(
                                    isLoading = false,
                                    message = PlannerMessage(
                                        "Refused: this JSON belongs to $parsedTag, not $tag. " +
                                            "Import it as a separate account instead.",
                                        isError = true,
                                    ),
                                )
                            }
                            return@launch
                        }
                        importJson(json)
                    }
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        isLoading = false,
                        message = PlannerMessage(
                            "Could not read the JSON: ${error.message ?: error.javaClass.simpleName}",
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    // ---- messages ---------------------------------------------------------

    fun showMessage(text: String) {
        _ui.update { it.copy(message = PlannerMessage(text)) }
    }

    fun showError(text: String) {
        _ui.update { it.copy(message = PlannerMessage(text, isError = true)) }
    }

    fun dismissMessage() {
        _ui.update { it.copy(message = null) }
    }

    fun copyToClipboard(tag: String, context: Context) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("playerTag", tag))
        Toast.makeText(context, "Player tag copied", Toast.LENGTH_SHORT).show()
    }

    // ---- derived text -----------------------------------------------------

    fun dryRunDecision(ui: UiState = _ui.value): String {
        val profile = ui.activeProfile ?: return "No profile selected."
        if (ui.verification?.authorizesSession != true) {
            return "Account not confirmed — confirm ${profile.tag} before a plan can be reviewed."
        }
        if (ui.evidence == null) {
            return "No scan recorded — run Scan screen in the controller."
        }
        ui.planRefusal?.let { return it }
        val plan = ui.plan ?: return "No plan computed."
        val head = plan.head ?: return plan.items.firstOrNull()?.reasons?.firstOrNull()
            ?.replaceFirstChar { it.uppercase() }
            ?: "No wall level needs pieces."
        return "Next preview: L${head.level} → L${head.targetLevel} at " +
            "${head.price?.let { compact(it) } ?: "?"} ${head.currency ?: "?"} " +
            "(${head.remaining} piece${if (head.remaining == 1) "" else "s"} left)."
    }

    fun scanOutcomeLabel(ui: UiState = _ui.value): String =
        ui.evidence?.outcome?.label ?: "No scan"

    fun compact(value: Long): String = when {
        value >= 1_000_000_000L -> "${oneDecimal(value / 1_000_000_000.0)}B"
        value >= 1_000_000L -> "${oneDecimal(value / 1_000_000.0)}M"
        value >= 1_000L -> "${oneDecimal(value / 1_000.0)}K"
        else -> value.toString()
    }

    private fun oneDecimal(value: Double): String {
        val rounded = Math.round(value * 10.0) / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toLong().toString()
        else String.format(java.util.Locale.US, "%.1f", rounded)
    }

    companion object {
        /** Hard cap for a picked export file; the fixtures are ~20 KB. */
        const val MAX_IMPORT_BYTES = 2 * 1024 * 1024
    }
}
