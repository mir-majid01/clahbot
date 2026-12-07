package com.clahbot.ui.dashboard

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clahbot.ui.design.AcChip
import com.clahbot.ui.design.AcDisclosureHeader
import com.clahbot.ui.design.AcDivider
import com.clahbot.ui.design.AcEmptyState
import com.clahbot.ui.design.AcKeyValueRow
import com.clahbot.ui.design.AcMenuItem
import com.clahbot.ui.design.AcMetricGrid
import com.clahbot.ui.design.AcOverflowMenu
import com.clahbot.ui.design.AcPrimaryButton
import com.clahbot.ui.design.AcSecondaryButton
import com.clahbot.ui.design.AcSectionLabel
import com.clahbot.ui.design.AcSurface
import com.clahbot.ui.design.AcTextAction
import com.clahbot.ui.design.AcTone
import com.clahbot.ui.design.Ds
import com.clahbot.walls.village.LevelStatus
import com.clahbot.walls.AutoWallsScan
import com.clahbot.walls.village.ManualReconciliation
import com.clahbot.walls.village.PlayerTagOcrReader
import com.clahbot.walls.village.PlayerTagRead
import com.clahbot.walls.village.ProfileVerification
import com.clahbot.walls.village.VillageImportReader
import com.clahbot.walls.village.VillagePlannerPresenter
import com.clahbot.walls.village.VillageProfileRepository
import com.clahbot.walls.village.WallInventoryMath
import com.clahbot.walls.village.WallReconciliation
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val VERIFICATION_DELAY_SECONDS = 12

/**
 * Village Planner dashboard.
 *
 * The imported JSON is always presented as a snapshot. Live wall counts,
 * verification and authorization come from separate session state in the one
 * shared [VillageProfileRepository]. This surface has no upgrade action.
 *
 * Layout order: profiles and actions, the active profile, imported-vs-live
 * inventory, priority, verification, builder evidence, then authorization
 * detail. Long explanations live behind disclosures, not in the main flow.
 */
@Composable
fun AcVillagePlannerSection(
    repository: VillageProfileRepository,
    plannerAction: String? = null,
    plannerTag: String? = null,
    plannerRequestId: Long = 0L,
) {
    val state by repository.state.collectAsState()
    val context = LocalContext.current
    val plannerScope = rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf(true) }
    var importBusy by rememberSaveable { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var noticeIsError by rememberSaveable { mutableStateOf(false) }
    var showPasteDialog by rememberSaveable { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var pendingDeleteTag by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingRenameTag by rememberSaveable { mutableStateOf<String?>(null) }
    var renameDisplayName by remember { mutableStateOf("") }
    var pendingEditTag by rememberSaveable { mutableStateOf<String?>(null) }
    var editJsonText by remember { mutableStateOf("") }
    var verificationBusy by rememberSaveable { mutableStateOf(false) }
    var verificationCountdown by rememberSaveable { mutableStateOf(0) }
    var verificationError by rememberSaveable { mutableStateOf<String?>(null) }
    var detailsOpen by rememberSaveable { mutableStateOf(false) }
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var priorityOpen by rememberSaveable { mutableStateOf(false) }
    var exportBusy by remember { mutableStateOf(false) }
    var exportPendingJson by remember { mutableStateOf<String?>(null) }
    var exportUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var baselineConfirmJson by remember { mutableStateOf<String?>(null) }
    var baselineConfirmDetail by remember { mutableStateOf("") }
    val timeFormat = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    suspend fun importJson(json: String, confirmBaselineTransition: Boolean = false) {
        importBusy = true
        notice = null
        try {
            val knownProfiles = repository.state.value.profiles.associateBy { it.tag }
            val activeBeforeImport = repository.state.value.activeTag
            when (val result = repository.import(json, confirmBaselineTransition = confirmBaselineTransition)) {
                is VillageProfileRepository.ImportResult.Success -> {
                    val warning = result.profile.warnings.firstOrNull()
                    val replaced = knownProfiles[result.profile.tag] != null
                    val remainsActive = activeBeforeImport == result.profile.tag
                    notice = buildString {
                        append(if (replaced) "Replaced " else "Imported ")
                        append(result.profile.tag)
                        if (replaced) {
                            append(". The newer snapshot replaced the old inventory; priority and history were kept, while progress counters reset.")
                        } else {
                            append(".")
                        }
                        append(
                            if (remainsActive) {
                                " It remains the active profile."
                            } else {
                                " Select it explicitly to make it active."
                            }
                        )
                        if (warning != null) append(" Warning: ").append(warning)
                    }
                    noticeIsError = false
                }
                is VillageProfileRepository.ImportResult.Failure -> {
                    notice = result.errors.joinToString("\n")
                    noticeIsError = true
                }
                is VillageProfileRepository.ImportResult.NeedsBaselineConfirmation -> {
                    // Nothing was written: the user must confirm that confirmed
                    // progress may be reset by this snapshot.
                    baselineConfirmJson = json
                    baselineConfirmDetail = result.detail
                    notice = result.detail
                    noticeIsError = false
                }
            }
        } finally {
            importBusy = false
        }
    }

    fun startImport(json: String) {
        if (importBusy) return
        plannerScope.launch { importJson(json) }
    }

    val villageFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        plannerScope.launch {
            importBusy = true
            try {
                when (val result = VillageImportReader.read(context = context, uri = uri)) {
                    is VillageImportReader.Result.Text -> importJson(result.json)
                    is VillageImportReader.Result.Failure -> {
                        notice = result.reason
                        noticeIsError = true
                    }
                }
            } finally {
                importBusy = false
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        exportUri = uri
        val json = exportPendingJson
        exportPendingJson = null
        if (uri != null && json != null) {
            plannerScope.launch {
                exportBusy = true
                try {
                    context.contentResolver.openOutputStream(uri)
                        ?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    notice = "JSON exported"
                    noticeIsError = false
                } catch (e: Exception) {
                    notice = "Export failed: ${e.message}"
                    noticeIsError = true
                } finally {
                    exportBusy = false
                }
            }
        }
    }

    fun exportProfile(tag: String) {
        plannerScope.launch {
            val json = repository.exportProfile(tag)
            if (json != null) {
                exportPendingJson = json
                exportLauncher.launch("application/json")
            } else {
                notice = "Could not export $tag"
                noticeIsError = true
            }
        }
    }

    /** One verification path shared by the button and the controller intent. */
    fun startVerification() {
        val expectedTag = repository.state.value.activeTag
        if (expectedTag == null) {
            notice = "Select a profile before verifying."
            noticeIsError = true
            return
        }
        if (verificationBusy) return
        verificationError = null
        verificationBusy = true
        verificationCountdown = VERIFICATION_DELAY_SECONDS
        plannerScope.launch {
            try {
                for (second in VERIFICATION_DELAY_SECONDS downTo 1) {
                    verificationCountdown = second
                    delay(1_000)
                }
                verificationCountdown = 0
                when (val result = PlayerTagOcrReader().read()) {
                    is PlayerTagOcrReader.Result.Success -> {
                        if (repository.state.value.activeTag != expectedTag) {
                            verificationError =
                                "The active profile changed while the player tag was being read. " +
                                    "The stale OCR result was discarded; verify the new profile again."
                        } else {
                            val detail = when (result.read.outcome) {
                                PlayerTagRead.Outcome.READABLE -> ""
                                PlayerTagRead.Outcome.UNREADABLE ->
                                    "OCR read ${result.lineCount} line(s) but found no nine-character # player tag"
                                PlayerTagRead.Outcome.AMBIGUOUS ->
                                    "OCR read multiple distinct nine-character # player tags"
                            }
                            repository.applyPlayerTagRead(result.read, detail)
                            if (result.read.outcome == PlayerTagRead.Outcome.UNREADABLE) {
                                verificationError =
                                    "Player tag was not readable; manual confirmation is available."
                            } else if (result.read.outcome == PlayerTagRead.Outcome.AMBIGUOUS) {
                                verificationError =
                                    "Multiple player tags were readable. Resolve the profile screen and verify again."
                            }
                        }
                    }
                    is PlayerTagOcrReader.Result.Failure -> {
                        verificationError = result.reason
                    }
                }
            } finally {
                verificationBusy = false
                verificationCountdown = 0
            }
        }
    }

    // Controller / notification entry point. The request id changes per intent,
    // so the same action can be requested twice in one activity session.
    LaunchedEffect(plannerRequestId, plannerAction) {
        // A bare "open the planner" request (the controller's Village entry)
        // carries no action: it expands the section and stops there. Previously
        // such a request was dropped, so the button opened the dashboard at the
        // top instead of the planner.
        if (plannerRequestId == 0L) return@LaunchedEffect
        expanded = true
        val action = plannerAction ?: return@LaunchedEffect
        when (action) {
            "verify" -> startVerification()
            "import" -> showPasteDialog = true
            "export" -> state.activeTag?.let { exportProfile(it) }
            "switch" -> {
                notice = "Select a profile below to make it active."
                noticeIsError = false
            }
            "rename" -> plannerTag?.let { tag ->
                pendingRenameTag = tag
                renameDisplayName = state.profiles.firstOrNull { it.tag == tag }?.displayName ?: ""
            }
            "edit" -> plannerTag?.let { tag ->
                state.profiles.firstOrNull { it.tag == tag }?.let { profile ->
                    pendingEditTag = tag
                    editJsonText = profile.originalJson
                }
            }
            "delete" -> plannerTag?.let { pendingDeleteTag = it }
        }
    }

    // --- dialogs -----------------------------------------------------------------

    if (showPasteDialog) {
        AlertDialog(
            onDismissRequest = { if (!importBusy) showPasteDialog = false },
            title = { Text("Paste village JSON") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Paste the complete Clash of Clans village export. The original text is stored unchanged.",
                        fontSize = 12.sp,
                        color = Color(Ds.MUTED),
                    )
                    OutlinedTextField(
                        label = { Text("Village JSON") },
                        value = pasteText,
                        onValueChange = { pasteText = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 8,
                        maxLines = 12,
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color(Ds.TEXT),
                            unfocusedTextColor = Color(Ds.TEXT),
                            focusedBorderColor = Color(Ds.ACCENT),
                            unfocusedBorderColor = Color(Ds.PANEL_BORDER),
                        ),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = pasteText.isNotBlank() && !importBusy,
                    onClick = {
                        showPasteDialog = false
                        startImport(pasteText)
                        pasteText = ""
                    },
                ) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) { Text("Cancel") }
            },
        )
    }

    pendingRenameTag?.let { tag ->
        AlertDialog(
            onDismissRequest = { pendingRenameTag = null; renameDisplayName = "" },
            title = { Text("Rename profile") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "The canonical player tag stays the unique account key. Only the display name changes.",
                        fontSize = 12.sp,
                        color = Color(Ds.MUTED),
                    )
                    OutlinedTextField(
                        label = { Text("Display name") },
                        value = renameDisplayName,
                        onValueChange = { renameDisplayName = it },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 1,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = renameDisplayName.isNotBlank(),
                    onClick = {
                        pendingRenameTag = null
                        val newName = renameDisplayName
                        renameDisplayName = ""
                        plannerScope.launch {
                            val saved = repository.renameProfile(tag, newName)
                            notice = if (saved) "Renamed to $newName" else "Could not rename $tag"
                            noticeIsError = !saved
                        }
                    },
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRenameTag = null; renameDisplayName = "" }) { Text("Cancel") }
            },
        )
    }

    pendingEditTag?.let { tag ->
        AlertDialog(
            onDismissRequest = { pendingEditTag = null; editJsonText = "" },
            title = { Text("Replace imported JSON") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Paste the updated village export. The canonical player tag must match the existing account; " +
                            "priority order and upgrade history are preserved.",
                        fontSize = 12.sp,
                        color = Color(Ds.MUTED),
                    )
                    OutlinedTextField(
                        label = { Text("Village JSON") },
                        value = editJsonText,
                        onValueChange = { editJsonText = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 6,
                        maxLines = 10,
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 11.sp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = editJsonText.isNotBlank(),
                    onClick = {
                        pendingEditTag = null
                        val json = editJsonText
                        editJsonText = ""
                        plannerScope.launch {
                            val saved = repository.replaceProfileJson(tag, json)
                            notice = if (saved) "Replaced JSON for $tag" else "Could not replace JSON for $tag"
                            noticeIsError = !saved
                        }
                    },
                ) { Text("Replace") }
            },
            dismissButton = {
                TextButton(onClick = { pendingEditTag = null; editJsonText = "" }) { Text("Cancel") }
            },
        )
    }

    pendingDeleteTag?.let { tag ->
        AlertDialog(
            onDismissRequest = { pendingDeleteTag = null },
            title = { Text("Delete saved profile?") },
            text = {
                Text(
                    "$tag and its saved priorities, progress and verified history will be removed from this device.",
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeleteTag = null
                    plannerScope.launch {
                        val deleted = repository.deleteProfile(tag)
                        notice = if (deleted) "Deleted $tag" else "Could not delete $tag"
                        noticeIsError = !deleted
                    }
                }) { Text("Delete", color = Color(Ds.DANGER_TEXT)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteTag = null }) { Text("Cancel") }
            },
        )
    }

    // --- surface -----------------------------------------------------------------

    val activeProfile = state.profiles.firstOrNull { it.tag == state.activeTag }
    val verification = state.verification
    val verifyChip = verificationChip(verification)

    AcSurface {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Village Planner",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.TEXT),
                )
                Text(
                    "Imported snapshots · read-only scan evidence",
                    fontSize = 11.sp,
                    color = Color(Ds.MUTED),
                )
            }
            AcChip("READ ONLY", AcTone.WARN)
            Spacer(Modifier.width(4.dp))
            AcTextAction(if (expanded) "Collapse" else "Expand", onClick = { expanded = !expanded })
        }

        if (!expanded) return@AcSurface

        Spacer(Modifier.height(10.dp))

        // The file is read off the main thread now; until it lands, say so
        // instead of claiming there is no profile.
        if (state.loading) {
            Text(
                "Loading village profiles…",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Color(Ds.TEXT),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Saved planner data is being read in the background; this screen stays responsive.",
                fontSize = 11.sp,
                color = Color(Ds.MUTED),
            )
            return@AcSurface
        }

        if (state.profiles.isEmpty()) {
            AcEmptyState(
                title = "No village profile",
                body = "Import a Clash village export to track wall inventory, priority and optional tag checks.",
            ) {
                AcPrimaryButton(
                    label = if (importBusy) "Importing…" else "Paste JSON",
                    onClick = { showPasteDialog = true },
                    enabled = !importBusy,
                    modifier = Modifier.weight(1f),
                )
                AcSecondaryButton(
                    label = "Choose file",
                    onClick = {
                        villageFileLauncher.launch(
                            arrayOf("application/json", "text/plain", "application/octet-stream")
                        )
                    },
                    enabled = !importBusy,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AcPrimaryButton(
                    label = if (importBusy) "Importing…" else "Paste JSON",
                    onClick = { showPasteDialog = true },
                    enabled = !importBusy,
                    modifier = Modifier.weight(1f),
                )
                AcSecondaryButton(
                    label = "Choose JSON file",
                    onClick = {
                        villageFileLauncher.launch(
                            arrayOf("application/json", "text/plain", "application/octet-stream")
                        )
                    },
                    enabled = !importBusy,
                    modifier = Modifier.weight(1f),
                )
            }

            notice?.let { message ->
                Spacer(Modifier.height(8.dp))
                Text(
                    message,
                    fontSize = 10.5.sp,
                    color = if (noticeIsError) Color(Ds.DANGER_TEXT) else Color(Ds.SUCCESS),
                    lineHeight = 14.sp,
                )
            }

            AcDivider()

            AcSectionLabel("SAVED PROFILES", meta = "${state.profiles.size}")
            state.profiles.forEach { profile ->
                val profileExportAge = System.currentTimeMillis() - profile.village.exportTimestampMillis
                PlannerProfileCard(
                    tag = profile.tag,
                    displayName = profile.displayName,
                    townHall = profile.village.townHallLevel,
                    wallCount = profile.village.totalWallCount,
                    importedAt = timeFormat.format(Date(profile.importedAtMillis)),
                    stale = profileExportAge > WallReconciliation.DEFAULT_STALE_AFTER_MILLIS,
                    incomplete = profile.village.walls.isEmpty(),
                    uncertain = profile.progress.uncertain,
                    active = profile.tag == state.activeTag,
                    verification = if (profile.tag == state.activeTag) verifyChip else null,
                    onSelect = {
                        plannerScope.launch {
                            when (val result = repository.setActiveTag(profile.tag)) {
                                is VillageProfileRepository.SelectionResult.Selected -> {
                                    notice = "Active profile: ${result.tag}. Verification was reset."
                                    noticeIsError = false
                                    verificationError = null
                                }
                                is VillageProfileRepository.SelectionResult.Failure -> {
                                    notice = result.reason
                                    noticeIsError = true
                                }
                                VillageProfileRepository.SelectionResult.Cleared -> Unit
                            }
                        }
                    },
                    onRename = {
                        pendingRenameTag = profile.tag
                        renameDisplayName = profile.displayName ?: ""
                    },
                    onEdit = {
                        pendingEditTag = profile.tag
                        editJsonText = profile.originalJson
                    },
                    onExport = { exportProfile(profile.tag) },
                    onDelete = { pendingDeleteTag = profile.tag },
                )
                Spacer(Modifier.height(6.dp))
            }

            if (activeProfile == null) {
                AcEmptyState(
                    title = "No active profile",
                    body = "Live reconciliation and priority need an explicitly selected profile.",
                ) {
                    AcTextAction("Select a profile above") {}
                }
            } else {
                val profile = activeProfile
                val exportAge = System.currentTimeMillis() - profile.village.exportTimestampMillis
                val stale = exportAge > WallReconciliation.DEFAULT_STALE_AFTER_MILLIS
                val expected = remember(profile) {
                    WallInventoryMath.expectedAfterVerified(profile.village, profile.progress).counts
                }
                val imported = remember(profile) {
                    WallInventoryMath.importedByLevel(profile.village)
                }
                val reconciliation = state.runtime.reconciliation
                val levels = remember(imported, expected, reconciliation) {
                    (
                        imported.keys +
                            expected.keys +
                            reconciliation?.levels.orEmpty().map { it.level }
                        ).sorted()
                }
                val maxWallLevel = profile.village.townHallLevel
                    ?.let { WallInventoryMath.maxWallLevelForTownHall(it) }
                val importedTotal = imported.values.sum()
                val expectedTotal = expected.values.sum()
                val liveTotal: Int? = reconciliation?.let { live ->
                    levels.sumOf { level ->
                        live.levels.firstOrNull { it.level == level }?.liveDetected ?: 0
                    }
                }
                val maxLevelPieces = maxWallLevel?.let { expected[it] ?: 0 } ?: 0
                val remainingTotal = (expectedTotal - maxLevelPieces).coerceAtLeast(0)

                AcDivider()

                // --- Active profile -------------------------------------------------
                AcSectionLabel("ACTIVE PROFILE")
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
                        .background(Color(Ds.SELECTED_ROW))
                        .border(1.dp, Color(Ds.SELECTED_ROW_BORDER), RoundedCornerShape(Ds.RADIUS_ROW.dp))
                        .padding(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            profile.displayName ?: profile.tag,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(Ds.TEXT),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        AcChip(verifyChip.first, verifyChip.second)
                    }
                    Text(
                        profile.tag +
                            " · TH" + (profile.village.townHallLevel?.toString() ?: "unknown") +
                            " · ${profile.village.totalWallCount} imported wall(s)",
                        fontSize = 10.5.sp,
                        color = Color(Ds.MUTED),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AcPrimaryButton(
                            label = when {
                                verificationBusy && verificationCountdown > 0 ->
                                    "Switch to Clash — ${verificationCountdown}s"
                                verificationBusy -> "Reading tag…"
                                else -> "Re-check tag"
                            },
                            onClick = { startVerification() },
                            enabled = !verificationBusy,
                            modifier = Modifier.weight(1f),
                        )
                        AcSecondaryButton(
                            label = "Export JSON",
                            onClick = { exportProfile(profile.tag) },
                            enabled = !exportBusy,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        "Optional tag check: reads the player tag from the Clash profile screen after " +
                            "$VERIFICATION_DELAY_SECONDS s. It never blocks planning or upgrades.",
                        fontSize = 9.5.sp,
                        color = Color(Ds.MUTED),
                        modifier = Modifier.padding(top = 6.dp),
                        lineHeight = 13.sp,
                    )
                }

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AcChip(
                        if (stale) "SNAPSHOT STALE" else "SNAPSHOT",
                        if (stale) AcTone.WARN else AcTone.ACCENT,
                    )
                    Spacer(Modifier.width(6.dp))
                    AcChip(
                        if (reconciliation?.coverageComplete == true) "LIVE SCAN" else "NO COMPLETE SCAN",
                        if (reconciliation?.coverageComplete == true) AcTone.SUCCESS else AcTone.NEUTRAL,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "export " + ageLabel(exportAge),
                        fontSize = 9.5.sp,
                        color = if (stale) Color(Ds.WARN) else Color(Ds.MUTED),
                    )
                }
                Text(
                    "Imported JSON is never presented as a live game observation.",
                    fontSize = 9.5.sp,
                    color = Color(Ds.MUTED),
                    modifier = Modifier.padding(top = 3.dp),
                )

                profile.warnings.take(3).forEach { warning ->
                    Text(
                        "Warning: $warning",
                        fontSize = 9.5.sp,
                        color = Color(Ds.WARN),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (profile.warnings.size > 3) {
                    Text(
                        "${profile.warnings.size - 3} more parser warning(s) saved with this profile.",
                        fontSize = 9.5.sp,
                        color = Color(Ds.MUTED),
                    )
                }

                AcDivider()

                // --- Inventory summary ----------------------------------------------
                AcSectionLabel("INVENTORY")
                AcMetricGrid(
                    metrics = listOf(
                        Triple("Imported walls", importedTotal.toString(), AcTone.NEUTRAL),
                        Triple("Expected now", expectedTotal.toString(), AcTone.NEUTRAL),
                        Triple(
                            "Live detected",
                            liveTotal?.toString() ?: "—",
                            if (liveTotal == null) AcTone.NEUTRAL else AcTone.ACCENT,
                        ),
                        Triple(
                            "Remaining",
                            remainingTotal.toString(),
                            if (remainingTotal > 0) AcTone.WARN else AcTone.SUCCESS,
                        ),
                        Triple(
                            "Verified upgrades",
                            profile.progress.totalVerifiedUpgrades.toString(),
                            AcTone.SUCCESS,
                        ),
                        Triple(
                            "Max wall level",
                            maxWallLevel?.toString() ?: "unknown",
                            if (maxWallLevel == null) AcTone.WARN else AcTone.NEUTRAL,
                        ),
                    ),
                )
                Text(
                    "Remaining counts pieces below the profile's max wall level. " +
                        "Expected is the imported inventory after verified upgrades.",
                    fontSize = 9.sp,
                    color = Color(Ds.MUTED),
                    modifier = Modifier.padding(top = 6.dp),
                    lineHeight = 12.sp,
                )

                if (levels.isEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "No home-village wall inventory was imported. This profile cannot produce wall targets.",
                        fontSize = 10.5.sp,
                        color = Color(Ds.WARN),
                    )
                } else {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Level · imported → expected · live detected",
                        fontSize = 9.sp,
                        color = Color(Ds.MUTED),
                    )
                    levels.forEach { level ->
                        val levelReconciliation = reconciliation?.levels?.firstOrNull { it.level == level }
                        PlannerInventoryRow(
                            level = level,
                            imported = imported[level] ?: 0,
                            expected = expected[level] ?: 0,
                            live = levelReconciliation?.liveDetected,
                            status = levelReconciliation?.status,
                        )
                    }
                }

                if (profile.progress.uncertain) {
                    Text(
                        "Progress is uncertain: verified history is inconsistent with the import.",
                        fontSize = 9.5.sp,
                        color = Color(Ds.WARN),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                AcDivider()

                // --- Priority --------------------------------------------------------
                val priorityLevels = levels.filter { level -> (expected[level] ?: 0) > 0 }
                val orderedLevels = remember(state, priorityLevels) {
                    VillagePlannerPresenter.priorityOrder(state)
                        .filter { it in priorityLevels }
                }
                AcDisclosureHeader(
                    title = "Upgrade priority",
                    summary = if (orderedLevels.isEmpty()) {
                        "No level currently needs pieces"
                    } else {
                        orderedLevels.take(4).joinToString(" → ") { "L$it" } +
                            if (orderedLevels.size > 4) " …" else ""
                    },
                    expanded = priorityOpen,
                    onToggle = { priorityOpen = !priorityOpen },
                )
                AnimatedVisibility(
                    visible = priorityOpen,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    Column {
                        Text(
                            "Applies to this profile only. After a scan the shared runtime queue order is shown.",
                            fontSize = 9.5.sp,
                            color = Color(Ds.MUTED),
                        )
                        Spacer(Modifier.height(6.dp))
                        if (orderedLevels.isEmpty()) {
                            Text(
                                "No level currently has an expected wall piece to prioritize.",
                                fontSize = 10.sp,
                                color = Color(Ds.WARN),
                            )
                        } else {
                            fun savePriority(order: List<Int>) {
                                plannerScope.launch {
                                    val saved = repository.setPriorityOrder(profile.tag, order)
                                    if (!saved) {
                                        notice = "Could not save the priority order for ${profile.tag}."
                                        noticeIsError = true
                                    }
                                }
                            }
                            orderedLevels.forEachIndexed { index, level ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${index + 1}. L$level → L${level + 1}",
                                        fontSize = 11.sp,
                                        color = Color(Ds.TEXT),
                                        modifier = Modifier.weight(1f),
                                    )
                                    AcTextAction(
                                        "▲",
                                        onClick = {
                                            if (index > 0) {
                                                val next = orderedLevels.toMutableList()
                                                val moved = next.removeAt(index)
                                                next.add(index - 1, moved)
                                                savePriority(next)
                                            }
                                        },
                                        enabled = index > 0,
                                    )
                                    AcTextAction(
                                        "▼",
                                        onClick = {
                                            if (index < orderedLevels.lastIndex) {
                                                val next = orderedLevels.toMutableList()
                                                val moved = next.removeAt(index)
                                                next.add(index + 1, moved)
                                                savePriority(next)
                                            }
                                        },
                                        enabled = index < orderedLevels.lastIndex,
                                    )
                                }
                            }
                            AcTextAction("Clear custom order") {
                                plannerScope.launch {
                                    val saved = repository.setPriorityOrder(profile.tag, emptyList())
                                    if (!saved) {
                                        notice = "Could not clear the priority order for ${profile.tag}."
                                        noticeIsError = true
                                    }
                                }
                            }
                        }
                    }
                }

                AcDivider()

                // --- Last tag check (optional diagnostic) ----------------------------
                AcSectionLabel("LAST TAG CHECK (OPTIONAL)")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AcChip(verifyChip.first, verifyChip.second)
                    Spacer(Modifier.weight(1f))
                    AcTextAction(
                        label = if (verificationBusy) "Reading tag…" else "Re-check player tag",
                        onClick = { startVerification() },
                        enabled = !verificationBusy,
                    )
                }
                Text(
                    verification.label,
                    fontSize = 10.5.sp,
                    color = verifyChip.second.fg,
                    modifier = Modifier.padding(top = 2.dp),
                )
                if (verification.detail.isNotBlank()) {
                    Text(
                        verification.detail,
                        fontSize = 9.5.sp,
                        color = Color(Ds.MUTED),
                        modifier = Modifier.padding(top = 2.dp),
                        lineHeight = 13.sp,
                    )
                }
                verificationError?.let { error ->
                    Text(
                        error,
                        fontSize = 9.5.sp,
                        color = Color(Ds.WARN),
                        modifier = Modifier.padding(top = 4.dp),
                        lineHeight = 13.sp,
                    )
                }
                if (verification.readAttempted && verification.state == ProfileVerification.State.NONE) {
                    AcTextAction("Confirm this account manually") {
                        plannerScope.launch {
                            try {
                                repository.manuallyConfirm()
                            } catch (error: IllegalStateException) {
                                verificationError = error.message ?: "Manual confirmation was refused"
                            } catch (error: IllegalArgumentException) {
                                verificationError = error.message ?: "Manual confirmation was refused"
                            }
                        }
                    }
                }

                AcDivider()

                // --- Builder evidence (never inferred from the import) ---------------
                AcSectionLabel("BUILDER EVIDENCE")
                val scan = state.runtime.scan
                val builderConfident = scan != null &&
                    scan.builderDetected &&
                    scan.builderConfidence >= 0.70f &&
                    scan.builderFree != null &&
                    scan.builderTotal != null
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (builderConfident && scan != null) {
                            "${scan.builderFree}/${scan.builderTotal} free"
                        } else {
                            "Unknown"
                        },
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (builderConfident) Color(Ds.TEXT) else Color(Ds.WARN),
                        modifier = Modifier.weight(1f),
                    )
                    AcChip(
                        if (builderConfident) "LIVE" else "NO EVIDENCE",
                        if (builderConfident) AcTone.SUCCESS else AcTone.NEUTRAL,
                    )
                }
                Text(
                    if (scan == null) {
                        "No live scan yet. Builder availability is never inferred from imported JSON."
                    } else {
                        "From the last published scan · confidence " +
                            "%.0f%%".format(Locale.US, scan.builderConfidence * 100) +
                            " · Goblin builder " + when {
                                !scan.builderGoblinKnown -> "unknown"
                                scan.builderGoblinOffer -> "offer detected"
                                else -> "no offer"
                            }
                    },
                    fontSize = 9.5.sp,
                    color = Color(Ds.MUTED),
                    modifier = Modifier.padding(top = 2.dp),
                    lineHeight = 13.sp,
                )
                if (scan != null) {
                    Text(
                        "Gold " + (scan.goldBalance?.let { "%,d".format(it) } ?: "—") +
                            " · Elixir " + (scan.elixirBalance?.let { "%,d".format(it) } ?: "—") +
                            " · read from the scan frame",
                        fontSize = 9.5.sp,
                        color = Color(Ds.MUTED),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }

                AcDivider()

                // --- Authorization ---------------------------------------------------
                val status = VillagePlannerPresenter.status(state)
                AcSectionLabel("AUTHORIZATION")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AcChip("UPGRADES DISABLED", AcTone.SUCCESS)
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (state.runtime.authorization?.allowed == true) "authorized" else "not authorized",
                        fontSize = 10.sp,
                        color = Color(Ds.MUTED),
                    )
                }
                Text(
                    "Real upgrades remain disabled; this planner never sends an upgrade tap.",
                    fontSize = 9.5.sp,
                    color = Color(Ds.MUTED),
                    modifier = Modifier.padding(top = 3.dp),
                    lineHeight = 13.sp,
                )
                AcDisclosureHeader(
                    title = "Safety diagnostics",
                    summary = "Refusal reasons and reconciliation detail",
                    expanded = detailsOpen,
                    onToggle = { detailsOpen = !detailsOpen },
                )
                AnimatedVisibility(
                    visible = detailsOpen,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    Column {
                        AcKeyValueRow("Profile", status.profile)
                        AcKeyValueRow("Last tag check", status.verification)
                        AcKeyValueRow("Scan", status.scan)
                        AcKeyValueRow("Priority", status.priority)
                        AcKeyValueRow("Refusal", status.refusal, AcTone.WARN)
                        reconciliation?.let { live ->
                            AcKeyValueRow(
                                "Reconciliation",
                                "expected ${live.expectedTotal} · live ${live.liveDetectedTotal} · " +
                                    (if (live.coverageComplete) "complete" else "incomplete") +
                                    " · " + (if (live.uncertain) "uncertain" else "consistent"),
                                if (live.uncertain) AcTone.WARN else AcTone.NEUTRAL,
                            )
                            live.notes.take(4).forEach { note ->
                                Text(
                                    "• $note",
                                    fontSize = 9.5.sp,
                                    color = Color(Ds.MUTED),
                                    modifier = Modifier.padding(top = 1.dp),
                                )
                            }
                            // A clean L→L+1 difference may be an unrecorded manual
                            // upgrade. It is only a proposal: nothing is written
                            // until the user confirms it, and the stored event is
                            // marked MANUAL.
                            when (val proposal = remember(live) { ManualReconciliation.propose(live) }) {
                                is ManualReconciliation.Result.Proposal -> {
                                    Text(
                                        "Possible manual upgrade: ${proposal.proposal.summary}",
                                        fontSize = 9.5.sp,
                                        color = Color(Ds.TEXT),
                                        modifier = Modifier.padding(top = 3.dp),
                                    )
                                    AcTextAction(
                                        "Confirm ${proposal.proposal.count} manual upgrade(s) " +
                                            "L${proposal.proposal.fromLevel}→${proposal.proposal.targetLevel}",
                                    ) {
                                        plannerScope.launch {
                                            val saved = repository.confirmManualReconciliation(
                                                profile.tag,
                                                proposal.proposal,
                                            )
                                            notice = if (saved) {
                                                "Manual upgrade recorded as a separate MANUAL event."
                                            } else {
                                                "The manual event was refused (already recorded or no longer valid)."
                                            }
                                            noticeIsError = !saved
                                        }
                                    }
                                }
                                is ManualReconciliation.Result.Ambiguous -> Text(
                                    "Manual reconciliation is ambiguous: ${proposal.reason}",
                                    fontSize = 9.5.sp,
                                    color = Color(Ds.WARN),
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                                is ManualReconciliation.Result.None -> Unit
                            }
                        }
                        // --- Target following (dry run) ----------------------------
                        AcDivider()
                        AcSectionLabel("TARGET FOLLOWING (DRY RUN)")
                        AcKeyValueRow("Mode", VillagePlannerPresenter.targetingText(state))
                        state.runtime.explicitTarget?.let { target ->
                            AcKeyValueRow(
                                "Pinned target",
                                "${target.label} · next scan stops when the row is proven",
                            )
                        }
                        state.runtime.targetFollow?.let { follow ->
                            AcKeyValueRow(
                                "Follow",
                                follow.status.name.lowercase().replace('_', ' ') +
                                    (if (follow.viewport > 0) " · viewport ${follow.viewport}" else "") +
                                    (if (follow.stoppedEarly) " · stopped early" else " · list completed"),
                                if (follow.found) AcTone.SUCCESS else AcTone.WARN,
                            )
                            Text(
                                "• ${follow.detail}",
                                fontSize = 9.5.sp,
                                color = Color(Ds.MUTED),
                            )
                        }
                        val trackable = state.runtime.plan?.eligible.orEmpty().take(6)
                        if (trackable.isNotEmpty()) {
                            Text(
                                "Pin a row for the next scan (explicit mode):",
                                fontSize = 9.5.sp,
                                color = Color(Ds.MUTED),
                                modifier = Modifier.padding(top = 2.dp),
                            )
                            trackable.forEach { item ->
                                AcTextAction("Track L${item.level} x${item.remaining}") {
                                    plannerScope.launch {
                                        val pinned = repository.setExplicitTarget(item.level, item.remaining)
                                        notice = if (pinned) {
                                            "Next scan will follow L${item.level} and stop on evidence."
                                        } else {
                                            "That level is not in the imported inventory; nothing was pinned."
                                        }
                                        noticeIsError = !pinned
                                    }
                                }
                            }
                        }
                        if (state.runtime.explicitTarget != null) {
                            AcTextAction("Clear explicit target") {
                                plannerScope.launch {
                                    repository.clearExplicitTarget()
                                    notice = "Explicit target cleared; the next scan is a priority scan."
                                    noticeIsError = false
                                }
                            }
                        }
                        // Dry-run re-acquisition of the planned row on a fresh
                        // frame. A pick is only shown as ready when it passed
                        // identity, affordability and builder evidence.
                        state.runtime.reacquisition?.let { reacq ->
                            AcDivider()
                            AcSectionLabel("TARGET RE-ACQUISITION (DRY RUN)")
                            AcKeyValueRow(
                                "Row",
                                "L${reacq.level ?: "?"} · x${reacq.rowCount ?: "?"} · " +
                                    (reacq.price?.let { AutoWallsScan.priceLabel(it) } ?: "price unknown") +
                                    " " + (reacq.currency ?: "currency unknown"),
                            )
                            AcKeyValueRow("Row identity", reacq.rowId ?: "not recorded")
                            AcKeyValueRow(
                                "Scan",
                                timeFormat.format(
                                    Date(state.runtime.scan?.at ?: reacq.atMillis)
                                ),
                            )
                            AcKeyValueRow(
                                "Re-checked",
                                timeFormat.format(Date(reacq.atMillis)),
                            )
                            AcKeyValueRow(
                                "Result",
                                when {
                                    reacq.acquired && reacq.ready -> "re-acquired · READY (dry run, no tap)"
                                    reacq.acquired -> "re-acquired · NOT ready"
                                    else -> "refused"
                                },
                                if (reacq.acquired && reacq.ready) AcTone.SUCCESS else AcTone.WARN,
                            )
                            reacq.refusal?.let { AcKeyValueRow("Refusal", it, AcTone.WARN) }
                            reacq.blockers.forEach { blocker ->
                                Text(
                                    "• $blocker",
                                    fontSize = 9.5.sp,
                                    color = Color(Ds.WARN),
                                )
                            }
                        }
                        if (profile.history.isNotEmpty()) {
                            AcTextAction(
                                if (historyOpen) "Hide upgrade history" else
                                    "Show upgrade history (${profile.history.size})",
                                onClick = { historyOpen = !historyOpen },
                            )
                            if (historyOpen) {
                                profile.history.take(20).forEach { record ->
                                    Text(
                                        timeFormat.format(Date(record.atMillis)) +
                                            " · L${record.fromLevel}→${record.fromLevel + 1} · " +
                                            record.verification,
                                        fontSize = 9.5.sp,
                                        color = Color(Ds.MUTED),
                                    )
                                }
                            }
                        }
                    }
                }

                AcTextAction("Clear active profile selection") {
                    plannerScope.launch {
                        when (val result = repository.setActiveTag(null)) {
                            is VillageProfileRepository.SelectionResult.Cleared -> {
                                notice = "Active profile cleared. Verification and live-scan evidence were reset."
                                noticeIsError = false
                                verificationError = null
                            }
                            is VillageProfileRepository.SelectionResult.Failure -> {
                                notice = result.reason
                                noticeIsError = true
                            }
                            is VillageProfileRepository.SelectionResult.Selected -> Unit
                        }
                    }
                }

                exportUri?.let { uri ->
                    Text(
                        "Saved to ${uri.lastPathSegment}",
                        fontSize = 9.5.sp,
                        color = Color(Ds.SUCCESS),
                    )
                }
            }
        }
    }

    baselineConfirmJson?.let { pendingJson ->
        AlertDialog(
            onDismissRequest = {
                if (!importBusy) {
                    baselineConfirmJson = null
                    baselineConfirmDetail = ""
                }
            },
            title = { Text("Replace the source snapshot?") },
            text = {
                Text(
                    baselineConfirmDetail +
                        "\n\nThe imported JSON is replaced, confirmed progress is reset, and an " +
                        "auditable baseline transition is recorded. Upgrade history is kept."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !importBusy,
                    onClick = {
                        baselineConfirmJson = null
                        baselineConfirmDetail = ""
                        plannerScope.launch { importJson(pendingJson, confirmBaselineTransition = true) }
                    },
                ) { Text("Replace snapshot") }
            },
            dismissButton = {
                TextButton(
                    enabled = !importBusy,
                    onClick = {
                        baselineConfirmJson = null
                        baselineConfirmDetail = ""
                        notice = "Import cancelled; the stored snapshot and progress were left unchanged."
                        noticeIsError = false
                    },
                ) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun PlannerProfileCard(
    tag: String,
    displayName: String?,
    townHall: Int?,
    wallCount: Int,
    importedAt: String,
    stale: Boolean,
    incomplete: Boolean,
    uncertain: Boolean,
    active: Boolean,
    verification: Pair<String, AcTone>?,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
            .background(if (active) Color(Ds.SELECTED_ROW) else Color(Ds.INPUT))
            .border(
                1.dp,
                if (active) Color(Ds.SELECTED_ROW_BORDER) else Color(Ds.DIVIDER),
                RoundedCornerShape(Ds.RADIUS_ROW.dp),
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    displayName ?: tag,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.TEXT),
                    maxLines = 1,
                )
                Text(
                    buildString {
                        if (displayName != null) append("$tag · ")
                        append("TH${townHall ?: "?"} · $wallCount walls · $importedAt")
                    },
                    fontSize = 9.5.sp,
                    color = Color(Ds.MUTED),
                    maxLines = 1,
                )
            }
            AcOverflowMenu(
                items = listOf(
                    AcMenuItem(
                        label = if (active) "Reselect profile" else "Select profile",
                        onClick = onSelect,
                    ),
                    AcMenuItem("Rename", onClick = onRename),
                    AcMenuItem("Edit imported JSON", onClick = onEdit),
                    AcMenuItem("Export JSON", onClick = onExport),
                    AcMenuItem("Delete profile", destructive = true, onClick = onDelete),
                ),
                contentDescription = "Profile actions for $tag",
            )
        }
        Row(
            Modifier.padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (active) AcChip("ACTIVE", AcTone.SUCCESS)
            if (verification != null) {
                AcChip(verification.first, verification.second)
            } else {
                AcChip("NOT ACTIVE", AcTone.NEUTRAL)
            }
            if (stale) AcChip("STALE", AcTone.WARN)
            if (incomplete) AcChip("INCOMPLETE", AcTone.WARN)
            if (uncertain) AcChip("UNCERTAIN", AcTone.WARN)
        }
    }
}

/** Compact inventory row: level + status on one line, counts on the next. */
@Composable
private fun PlannerInventoryRow(
    level: Int,
    imported: Int,
    expected: Int,
    live: Int?,
    status: LevelStatus?,
) {
    val tone = when (status) {
        null, LevelStatus.MATCH -> AcTone.NEUTRAL
        else -> AcTone.WARN
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
            .background(Color(Ds.INPUT))
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Level $level",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = Color(Ds.TEXT),
                modifier = Modifier.weight(1f),
            )
            AcChip(levelStatusLabel(status), tone)
        }
        Text(
            "Imported $imported · Expected $expected · Live " + (live?.toString() ?: "—"),
            fontSize = 10.sp,
            color = Color(Ds.MUTED),
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

private fun verificationChip(verification: ProfileVerification): Pair<String, AcTone> =
    when (verification.state) {
        ProfileVerification.State.VERIFIED_OCR -> "TAG CHECKED" to AcTone.SUCCESS
        ProfileVerification.State.VERIFIED_MANUAL -> "TAG MANUAL" to AcTone.WARN
        ProfileVerification.State.MISMATCH -> "TAG MISMATCH" to AcTone.DANGER
        ProfileVerification.State.AMBIGUOUS -> "TAG AMBIGUOUS" to AcTone.DANGER
        // Optional diagnostic, never a blocker.
        ProfileVerification.State.NONE -> "TAG CHECK OPTIONAL" to AcTone.NEUTRAL
    }

private fun levelStatusLabel(status: LevelStatus?): String = when (status) {
    null -> "not scanned"
    LevelStatus.MATCH -> "match"
    LevelStatus.LIVE_LOWER -> "live lower"
    LevelStatus.LIVE_HIGHER -> "live higher"
    LevelStatus.AGGREGATED -> "aggregated"
    LevelStatus.ABSORBED_BY_AGGREGATION -> "absorbed"
    LevelStatus.NOT_SEEN -> "not seen"
    LevelStatus.UNEXPECTED_LEVEL -> "unexpected"
    LevelStatus.COUNT_UNREADABLE -> "count unreadable"
}

private fun ageLabel(millis: Long): String {
    val safe = millis.coerceAtLeast(0L)
    val minutes = safe / 60_000L
    val hours = minutes / 60L
    val days = hours / 24L
    return when {
        days > 0 -> "$days d old"
        hours > 0 -> "$hours h old"
        minutes > 0 -> "$minutes min old"
        else -> "just now"
    }
}
