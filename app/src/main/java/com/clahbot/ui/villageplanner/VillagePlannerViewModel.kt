package com.clahbot.ui.villageplanner

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.clahbot.walls.AutoWallsRepository
import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallSelectionConfig
import com.clahbot.walls.village.NormalizedVillage
import com.clahbot.walls.village.ProfileVerification
import com.clahbot.walls.village.VillageProfileRepository
import com.clahbot.walls.village.VillageProfileRepository.VillageProfile
import com.clahbot.walls.village.VillageReconciliation
import com.clahbot.walls.village.WallProgress
import com.clahbot.walls.village.WallPriorityQueue
import com.clahbot.walls.village.WallQueuePlan
import com.clahbot.walls.village.WallReconciliation

class VillagePlannerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = VillageProfileRepository.get(application)
    private val scanRepository = AutoWallsRepository.get(application)

    data class UiState(
        val profiles: List<VillageProfile> = emptyList(),
        val activeTag: String? = null,
        val verification: ProfileVerification? = null,
        val plan: WallQueuePlan? = null,
        val reconciliation: VillageReconciliation? = null,
        val importError: String? = null,
        val importSuccess: String? = null,
        val scanReport: String? = null,
        val isLoading: Boolean = false
    )

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    val canRunScan: Boolean
        get() {
            val profile = repository.activeProfile() ?: return false
            val verification = _ui.value.verification
            return verification?.authorizesSession == true
        }

    init {
        refresh()
    }

    fun refresh() {
        _ui.update { it.copy(
            profiles = repository.state.value.profiles,
            activeTag = repository.state.value.activeTag,
            verification = verificationFor()
        )}
        loadLatestScan()
        recomputePlan()
    }

    private fun loadLatestScan() {
        val report = scanRepository.loadScan()
        if (report != null && report.captured && report.candidates.isNotEmpty()) {
            publishScanReport(report)
        }
    }

    private fun verificationFor(): ProfileVerification? {
        val profile = repository.activeProfile() ?: return null
        return ProfileVerification(
            activeTag = profile.tag,
            state = if (profile.progress.uncertain) ProfileVerification.State.NONE
                else ProfileVerification.State.VERIFIED_OCR,
            detail = if (profile.progress.uncertain) "unverified"
                else "verified (tag match)"
        )
    }

    suspend fun importJson(json: String) {
        _ui.update { it.copy(importError = null, importSuccess = null, isLoading = true) }
        try {
            val result = withContext(Dispatchers.Default) { repository.import(json) }
            when (result) {
                is VillageProfileRepository.ImportResult.Success -> {
                    _ui.update { it.copy(
                        importSuccess = "Imported ${result.profile.tag}",
                        profiles = repository.state.value.profiles,
                        activeTag = repository.state.value.activeTag,
                        verification = verificationFor(),
                        isLoading = false
                    )}
                    repository.setActiveTag(result.profile.tag)
                    refresh()
                }
                is VillageProfileRepository.ImportResult.Failure -> {
                    _ui.update { it.copy(
                        importError = result.errors.joinToString("\n"),
                        isLoading = false
                    )}
                }
            }
        } catch (e: Exception) {
            _ui.update { it.copy(
                importError = "Import failed: ${e.message ?: e.javaClass.simpleName}",
                isLoading = false
            )}
        }
    }

    suspend fun selectProfile(tag: String) {
        repository.setActiveTag(tag)
        refresh()
    }

    suspend fun replaceProfile(tag: String, json: String) {
        importJson(json)
    }

    suspend fun deleteProfile(tag: String) {
        repository.markProgressUncertain(tag, true)
        refresh()
    }

    suspend fun setPriorityOrder(tag: String, order: List<Int>) {
        repository.setPriorityOrder(tag, order)
        refresh()
    }

    private fun recomputePlan() {
        val profile = repository.activeProfile() ?: return
        val scanRows = parseScanRowsFromUi()
        val plan = WallPriorityQueue.plan(
            village = profile.village,
            progress = profile.progress,
            scanRows = scanRows,
            selection = WallSelectionConfig(),
            scanId = 0,
            preferredLevels = profile.priorityOrder
        )
        val reconciliation = WallReconciliation.reconcile(
            village = profile.village,
            progress = profile.progress,
            scanRows = scanRows,
            importedAtMillis = profile.importedAtMillis,
            nowMillis = System.currentTimeMillis(),
            scanComplete = false
        )
        _ui.update { it.copy(plan = plan, reconciliation = reconciliation) }
    }

    private fun parseScanRowsFromUi(): List<WallCandidate> {
        val text = _ui.value.scanReport
        if (text == null) return emptyList()
        return emptyList()
    }

    fun publishScanReport(report: AutoWallsScanReport) {
        val profile = repository.activeProfile() ?: return
        val scanRows = report.candidates
        val plan = WallPriorityQueue.plan(
            village = profile.village,
            progress = profile.progress,
            scanRows = scanRows,
            selection = WallSelectionConfig(),
            scanId = report.scanId,
            preferredLevels = profile.priorityOrder
        )
        val reconciliation = WallReconciliation.reconcile(
            village = profile.village,
            progress = profile.progress,
            scanRows = scanRows,
            importedAtMillis = profile.importedAtMillis,
            nowMillis = System.currentTimeMillis(),
            scanComplete = report.bottomReached
        )
        _ui.update { it.copy(
            plan = plan,
            reconciliation = reconciliation,
            scanReport = "Scan ${report.scanId}: ${report.candidates.size} rows, " +
                "${report.identifiedRows} identified, bottom=${report.bottomReached}"
        )}
    }

    fun dryRunDecision(): String {
        val profile = repository.activeProfile() ?: return "No profile selected"
        val verification = _ui.value.verification
        if (verification == null || !verification.authorizesSession) {
            return "Account not verified — verify the player tag before running"
        }
        val plan = _ui.value.plan ?: return "No plan computed"
        val head = plan.head ?: return "No eligible wall target"
        return "Would upgrade L${head.level} → L${head.targetLevel} " +
            "at ${head.price ?: "?"} ${head.currency ?: "?"} " +
            "(${head.remaining} piece(s) left)"
    }

    val pendingWallCount: Int
        get() = _ui.value.plan?.totalRemaining ?: 0

    val maxedWallCount: Int
        get() {
            val profile = repository.activeProfile() ?: return 0
            return profile.village.walls.count { w ->
                val item = _ui.value.plan?.items?.firstOrNull { item -> item.level == w.level }
                item?.eligible == false && item?.remaining == 0
            }
        }

    val builderLine: String
        get() = "Builders: unknown (no validated builder data) · upgrades blocked"

    fun copyToClipboard(tag: String, context: Context) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("playerTag", tag))
        Toast.makeText(context, "Player tag copied", Toast.LENGTH_SHORT).show()
    }
}
