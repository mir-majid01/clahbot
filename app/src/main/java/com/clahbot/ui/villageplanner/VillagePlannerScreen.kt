package com.clahbot.ui.villageplanner

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.clahbot.data.SettingsStore
import com.clahbot.ui.design.Ds
import com.clahbot.ui.theme.AutoClashTheme
import com.clahbot.walls.village.ProfileVerification
import com.clahbot.walls.village.VillageProfileRepository.VillageProfile
import com.clahbot.walls.village.label
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Backdrop = Color(Ds.BACKDROP)
private val Panel = Color(Ds.PANEL)
private val PanelBorder = Color(Ds.PANEL_BORDER)
private val Ink = Color(Ds.TEXT)
private val Muted = Color(Ds.MUTED)
private val Accent = Color(Ds.ACCENT)
private val SuccessFg = Color(Ds.SUCCESS)
private val SuccessBg = Color(Ds.SUCCESS_BG)
private val WarnFg = Color(Ds.WARN)
private val WarnBg = Color(Ds.WARN_BG)
private val DangerFg = Color(Ds.DANGER_TEXT)
private val DangerBg = Color(0xFF3A1418)
private val InfoFg = Color(Ds.META_ACCENT)
private val InfoBg = Color(0xFF14243F)
private val SelectedRow = Color(Ds.SELECTED_ROW)
private val DividerColor = Color(Ds.DIVIDER)

/**
 * Village Planner â€” a read-only view over imported profiles, the last scan and
 * the priority queue.
 *
 * Everything scrolls in a single [LazyColumn] so the screen adapts to portrait
 * phones without clipping. Sections state their evidence explicitly: an
 * account is only "confirmed" after an explicit action, and a scan is only
 * "accepted" when its account identity, completeness and freshness all hold.
 */
@Composable
fun VillagePlannerScreen(
    viewModel: VillagePlannerViewModel,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val ui by viewModel.ui.collectAsState()
    val settings by SettingsStore.get(context).settings.collectAsState()

    // System back leaves the planner the same way the Close button does.
    BackHandler { onClose() }

    var showImport by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<VillageProfile?>(null) }
    var deleteTarget by remember { mutableStateOf<VillageProfile?>(null) }
    var priorityTarget by remember { mutableStateOf<VillageProfile?>(null) }
    var editTarget by remember { mutableStateOf<VillageProfile?>(null) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) viewModel.importFromUri(uri)
    }

    // The controller writes the scan while this screen may be in the
    // background; re-read on resume so a new scan is always visible.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val message = ui.message
    LaunchedEffect(message) {
        if (message != null) {
            delay(7_000)
            viewModel.dismissMessage()
        }
    }

    AutoClashTheme(settings.theme) {
        Scaffold(containerColor = Backdrop) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 12.dp,
                        bottom = 32.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item(key = "header") {
                        PlannerHeader(onClose = onClose)
                    }
                    if (message != null) {
                        item(key = "message") {
                            MessageBanner(
                                message = message,
                                onDismiss = viewModel::dismissMessage
                            )
                        }
                    }
                    if (ui.isLoading) {
                        item(key = "loading") {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = Accent,
                                trackColor = DividerColor
                            )
                        }
                    }

                    item(key = "active") {
                        ActiveAccountCard(
                            ui = ui,
                            onConfirm = viewModel::confirmAccountManually,
                            onResetVerification = viewModel::resetVerification,
                            onRefresh = viewModel::refresh
                        )
                    }

                    item(key = "accounts-title") {
                        SectionHeader(
                            title = "Saved accounts",
                            trailing = "${ui.profiles.size} imported"
                        )
                    }

                    if (ui.profiles.isEmpty()) {
                        item(key = "accounts-empty") {
                            EmptyAccountsCard(onImport = { showImport = true })
                        }
                    } else {
                        items(items = ui.profiles, key = { it.tag }) { profile ->
                            ProfileCard(
                                profile = profile,
                                isActive = profile.tag == ui.activeTag,
                                verification = if (profile.tag == ui.activeTag) ui.verification else null,
                                onSelect = { viewModel.selectProfile(profile.tag) },
                                onRename = { renameTarget = profile },
                                onEdit = { editTarget = profile },
                                onPriority = { priorityTarget = profile },
                                onDelete = { deleteTarget = profile },
                                onCopy = { viewModel.copyToClipboard(profile.tag, context) }
                            )
                        }
                    }

                    item(key = "scan") {
                        ScanEvidenceCard(ui = ui, onRefresh = viewModel::refresh)
                    }

                    item(key = "inventory") {
                        InventoryCard(ui = ui)
                    }

                    item(key = "priority") {
                        PriorityCard(
                            profile = ui.activeProfile,
                            onEdit = {
                                ui.activeProfile?.let { priorityTarget = it }
                            }
                        )
                    }

                    item(key = "plan") {
                        PlanPreviewCard(ui = ui, viewModel = viewModel)
                    }

                    item(key = "safety") {
                        SafetyFooter()
                    }
                }
            }
        }

        if (showImport) {
            ImportDialog(
                onDismiss = { showImport = false },
                onPickFile = {
                    showImport = false
                    filePicker.launch(arrayOf("*/*"))
                },
                onImport = { json ->
                    viewModel.importJson(json)
                    showImport = false
                }
            )
        }

        renameTarget?.let { profile ->
            RenameDialog(
                profile = profile,
                onDismiss = { renameTarget = null },
                onSave = { name ->
                    viewModel.renameProfile(profile.tag, name)
                    renameTarget = null
                }
            )
        }

        deleteTarget?.let { profile ->
            DeleteDialog(
                profile = profile,
                onDismiss = { deleteTarget = null },
                onDelete = {
                    viewModel.deleteProfile(profile.tag)
                    deleteTarget = null
                }
            )
        }

        priorityTarget?.let { profile ->
            PriorityDialog(
                profile = profile,
                onDismiss = { priorityTarget = null },
                onSave = { order ->
                    viewModel.setPriorityOrder(profile.tag, order)
                    priorityTarget = null
                },
                onClear = {
                    viewModel.setPriorityOrder(profile.tag, emptyList())
                    priorityTarget = null
                }
            )
        }

        editTarget?.let { profile ->
            EditJsonDialog(
                profile = profile,
                onDismiss = { editTarget = null },
                onSave = { json ->
                    viewModel.replaceProfile(profile.tag, json)
                    editTarget = null
                }
            )
        }
    }
}

// ---- header ---------------------------------------------------------------

@Composable
private fun PlannerHeader(onClose: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Village Planner",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "Profiles, scan evidence and the next wall target. Read-only.",
                fontSize = 12.sp,
                color = Muted
            )
        }
        Spacer(Modifier.width(8.dp))
        TextButton(
            onClick = onClose,
            modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
        ) {
            Text(text = "Close", fontSize = 13.sp, color = Ink)
        }
    }
}

@Composable
private fun SectionHeader(title: String, trailing: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = Ink
        )
        if (trailing != null) {
            Text(text = trailing, fontSize = 11.sp, color = Muted)
        }
    }
}

@Composable
private fun MessageBanner(
    message: VillagePlannerViewModel.PlannerMessage,
    onDismiss: () -> Unit,
) {
    val fg = if (message.isError) DangerFg else SuccessFg
    val bg = if (message.isError) DangerBg else SuccessBg
    SurfacePanel(color = bg, border = fg) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message.text,
                fontSize = 12.sp,
                color = fg,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 44.dp)
            ) {
                Text(text = "Dismiss", fontSize = 11.sp, color = fg)
            }
        }
    }
}

// ---- active account + verification ---------------------------------------

@Composable
private fun ActiveAccountCard(
    ui: VillagePlannerViewModel.UiState,
    onConfirm: () -> Unit,
    onResetVerification: () -> Unit,
    onRefresh: () -> Unit,
) {
    val profile = ui.activeProfile
    val verification = ui.verification

    SurfacePanel {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile?.label ?: "No active account",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = profile?.tag ?: "Import a profile to begin",
                        fontSize = 12.sp,
                        color = InfoFg
                    )
                }
                if (profile != null) {
                    StatusChip(text = "ACTIVE", fg = SuccessFg, bg = SuccessBg)
                }
            }

            if (profile != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "TH${profile.village.townHallLevel ?: "?"} Â· " +
                        "${profile.village.totalWallCount} wall pieces Â· " +
                        "imported ${formatDate(profile.importedAtMillis)}",
                    fontSize = 11.5.sp,
                    color = Muted
                )
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = DividerColor)
            Spacer(Modifier.height(12.dp))

            Text(
                text = "Account verification",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )
            Spacer(Modifier.height(6.dp))

            when {
                profile == null -> {
                    Text(
                        text = "Select or import an account. Verification is per account and " +
                            "never carried over silently.",
                        fontSize = 12.sp,
                        color = Muted
                    )
                }

                verification == null -> {
                    Text(text = "Verification unavailable.", fontSize = 12.sp, color = Muted)
                }

                else -> {
                    VerificationChip(verification)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = verification.detail,
                        fontSize = 12.sp,
                        color = if (verification.state == ProfileVerification.State.MISMATCH) DangerFg else Muted
                    )

                    if (verification.state == ProfileVerification.State.MISMATCH) {
                        Spacer(Modifier.height(8.dp))
                        StatusPanel(
                            text = "Refused: the latest scan names " +
                                "${verification.observedTag ?: "another account"}, not " +
                                "${profile.tag}. Nothing from that scan will be applied. " +
                                "Select the matching profile or re-scan on this account.",
                            fg = DangerFg,
                            bg = DangerBg
                        )
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onConfirm,
                            enabled = verification.state != ProfileVerification.State.MISMATCH,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Accent,
                                contentColor = Color.White,
                                disabledContainerColor = Color(Ds.BUTTON),
                                disabledContentColor = Muted
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text(
                                text = if (verification.state == ProfileVerification.State.NONE) {
                                    "Confirm manually"
                                } else {
                                    "Confirm again"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        if (verification.state != ProfileVerification.State.NONE) {
                            OutlinedButton(
                                onClick = onResetVerification,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                            ) {
                                Text(text = "Clear", fontSize = 12.sp, color = Ink)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "This build has no on-device player-tag reader, so confirmation is " +
                            "manual and labelled as such. A scan from a different account always " +
                            "overrides it with a mismatch.",
                        fontSize = 10.5.sp,
                        color = Muted
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            TextButton(
                onClick = onRefresh,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 44.dp)
            ) {
                Text(text = "Refresh evidence", fontSize = 12.sp, color = InfoFg)
            }
        }
    }
}

@Composable
private fun VerificationChip(verification: ProfileVerification) {
    val (fg, bg) = when (verification.state) {
        ProfileVerification.State.VERIFIED_OCR -> SuccessFg to SuccessBg
        ProfileVerification.State.VERIFIED_MANUAL -> WarnFg to WarnBg
        ProfileVerification.State.MISMATCH -> DangerFg to DangerBg
        ProfileVerification.State.NONE -> WarnFg to WarnBg
    }
    val text = when (verification.state) {
        ProfileVerification.State.VERIFIED_OCR -> "CONFIRMED Â· TAG MATCH"
        ProfileVerification.State.VERIFIED_MANUAL -> "CONFIRMED Â· MANUAL"
        ProfileVerification.State.MISMATCH -> "MISMATCH Â· WRONG ACCOUNT"
        ProfileVerification.State.NONE -> "NOT CONFIRMED"
    }
    StatusChip(text = text, fg = fg, bg = bg)
}

// ---- profile card ---------------------------------------------------------

@Composable
private fun ProfileCard(
    profile: VillageProfile,
    isActive: Boolean,
    verification: ProfileVerification?,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onEdit: () -> Unit,
    onPriority: () -> Unit,
    onDelete: () -> Unit,
    onCopy: () -> Unit,
) {
    SurfacePanel(
        color = if (isActive) SelectedRow else Panel,
        border = if (isActive) Color(Ds.SELECTED_ROW_BORDER) else PanelBorder
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.label,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = profile.tag,
                        fontSize = 11.5.sp,
                        color = if (isActive) InfoFg else Muted
                    )
                }
                if (isActive) {
                    StatusChip(text = "ACTIVE", fg = SuccessFg, bg = SuccessBg)
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "TH${profile.village.townHallLevel ?: "?"} Â· " +
                    "${profile.village.totalWallCount} pieces Â· " +
                    "priority ${prioritySummary(profile.priorityOrder)}",
                fontSize = 11.sp,
                color = Muted
            )

            if (verification != null) {
                Spacer(Modifier.height(6.dp))
                val (fg, bg) = when (verification.state) {
                    ProfileVerification.State.VERIFIED_OCR -> SuccessFg to SuccessBg
                    ProfileVerification.State.VERIFIED_MANUAL -> WarnFg to WarnBg
                    ProfileVerification.State.MISMATCH -> DangerFg to DangerBg
                    ProfileVerification.State.NONE -> WarnFg to WarnBg
                }
                StatusChip(text = verification.label.uppercase(Locale.US), fg = fg, bg = bg)
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!isActive) {
                    Button(
                        onClick = onSelect,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 44.dp)
                    ) {
                        Text(text = "Select", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    OutlinedButton(
                        onClick = onCopy,
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 44.dp)
                    ) {
                        Text(text = "Copy tag", fontSize = 11.5.sp, color = Ink)
                    }
                }
                OutlinedButton(
                    onClick = onRename,
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = 44.dp)
                ) {
                    Text(text = "Rename", fontSize = 11.5.sp, color = Ink)
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onEdit,
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = 44.dp)
                ) {
                    Text(text = "Edit JSON", fontSize = 11.5.sp, color = InfoFg)
                }
                TextButton(
                    onClick = onPriority,
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = 44.dp)
                ) {
                    Text(text = "Priority", fontSize = 11.5.sp, color = InfoFg)
                }
                TextButton(
                    onClick = onDelete,
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = 44.dp)
                ) {
                    Text(text = "Delete", fontSize = 11.5.sp, color = DangerFg)
                }
            }
        }
    }
}

@Composable
private fun EmptyAccountsCard(onImport: () -> Unit) {
    SurfacePanel {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = "No imported profiles",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Import a Clash of Clans profile export (JSON). The player tag in the " +
                    "export becomes the account identity; the original text is stored verbatim.",
                fontSize = 12.sp,
                color = Muted
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onImport,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Accent,
                    contentColor = Color.White
                ),
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
            ) {
                Text(text = "Import JSON", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

// ---- scan evidence --------------------------------------------------------

@Composable
private fun ScanEvidenceCard(
    ui: VillagePlannerViewModel.UiState,
    onRefresh: () -> Unit,
) {
    val evidence = ui.evidence
    val activeTag = ui.activeProfile?.tag
    val now = remember(evidence) { System.currentTimeMillis() }

    SurfacePanel {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Last scan",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Ink,
                    modifier = Modifier.weight(1f)
                )
                if (evidence != null) {
                    Text(
                        text = "scan #${evidence.scanId}",
                        fontSize = 11.sp,
                        color = Muted
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            if (evidence == null) {
                Text(
                    text = "No scan recorded. Open the Buildings & Heroes wall list in Clash, " +
                        "then tap Scan screen in the floating controller. The planner reads that " +
                        "shared report â€” it never scans by itself.",
                    fontSize = 12.sp,
                    color = Muted
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val identityShort = when {
                        evidence.profileTag == null -> "UNKNOWN"
                        activeTag == null -> "NO ACTIVE PROFILE"
                        evidence.profileMatches(activeTag) -> "MATCH"
                        else -> "OTHER ACCOUNT"
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusChip(
                            text = "ACCOUNT Â· $identityShort",
                            fg = if (evidence.profileMatches(activeTag)) SuccessFg else DangerFg,
                            bg = if (evidence.profileMatches(activeTag)) SuccessBg else DangerBg
                        )
                        StatusChip(
                            text = if (evidence.isComplete) "COMPLETE" else "INCOMPLETE",
                            fg = if (evidence.isComplete) SuccessFg else WarnFg,
                            bg = if (evidence.isComplete) SuccessBg else WarnBg
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusChip(
                            text = if (evidence.isStale(now)) "STALE" else "FRESH",
                            fg = if (evidence.isStale(now)) WarnFg else SuccessFg,
                            bg = if (evidence.isStale(now)) WarnBg else SuccessBg
                        )
                        StatusChip(
                            text = evidence.outcome.label.uppercase(Locale.US),
                            fg = InfoFg,
                            bg = InfoBg
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = "${formatTime(evidence.atMillis)} Â· ${ui.scanAgeLabel} Â· " +
                        "${evidence.identifiedRows} identified of ${evidence.rows} row(s) Â· " +
                        "bottom ${if (evidence.bottomReached) "reached" else "not proven"}",
                    fontSize = 11.sp,
                    color = Muted
                )
                Text(
                    text = "Account on the scan: ${evidence.profileTag ?: "not recorded"}",
                    fontSize = 11.sp,
                    color = Muted
                )

                Spacer(Modifier.height(8.dp))
                val refusal = ui.planRefusal
                if (refusal != null) {
                    StatusPanel(text = refusal, fg = WarnFg, bg = WarnBg)
                } else {
                    StatusPanel(
                        text = "Accepted for planning: identity, completeness and freshness all " +
                            "hold. Execution is still blocked â€” see builder authority below.",
                        fg = SuccessFg,
                        bg = SuccessBg
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = onRefresh,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 44.dp)
            ) {
                Text(text = "Re-read last scan", fontSize = 12.sp, color = InfoFg)
            }
        }
    }
}

// ---- inventory ------------------------------------------------------------

@Composable
private fun InventoryCard(ui: VillagePlannerViewModel.UiState) {
    val rows = ui.inventory
    val pending = rows.sumOf { it.remaining }
    val active = ui.activeProfile

    SurfacePanel {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text(
                text = "Wall inventory",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )
            Spacer(Modifier.height(8.dp))

            if (active == null) {
                Text(
                    text = "Select a profile to see its wall levels.",
                    fontSize = 12.sp,
                    color = Muted
                )
                return@Column
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Metric(label = "Tracked", value = "${active.village.totalWallCount}")
                Metric(label = "Pending", value = "$pending")
                Metric(label = "Levels", value = "${rows.size}")
            }

            if (rows.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "The imported profile has no home-village wall rows.",
                    fontSize = 12.sp,
                    color = Muted
                )
                return@Column
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = DividerColor)
            rows.take(MAX_INVENTORY_ROWS).forEach { row ->
                InventoryRowView(row = row)
                HorizontalDivider(color = DividerColor)
            }
            if (rows.size > MAX_INVENTORY_ROWS) {
                Text(
                    text = "+${rows.size - MAX_INVENTORY_ROWS} more level(s) not shown",
                    fontSize = 11.sp,
                    color = Muted,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            ui.reconciliation?.let { reconciliation ->
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Reconciliation: " +
                        if (reconciliation.coverageComplete) "coverage complete" else "coverage incomplete" +
                        " Â· export " + if (reconciliation.staleImport) "stale" else "fresh" +
                        " Â· progress " + if (reconciliation.uncertain) "uncertain" else "certain",
                    fontSize = 11.sp,
                    color = if (reconciliation.uncertain) WarnFg else Muted
                )
                reconciliation.notes.take(3).forEach { note ->
                    Text(
                        text = "â€¢ $note",
                        fontSize = 10.5.sp,
                        color = Muted,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun InventoryRowView(row: VillagePlannerViewModel.InventoryRow) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "L${row.level} â†’ L${row.targetLevel}",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                color = Ink,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${row.remaining} left",
                fontSize = 12.sp,
                color = Ink,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = row.price?.let { "${compact(it)} ${row.currency ?: "?"}" } ?: "price unknown",
                fontSize = 11.sp,
                color = if (row.price != null) Muted else WarnFg,
                modifier = Modifier.weight(1.2f)
            )
        }
        Spacer(Modifier.height(4.dp))
        if (row.eligible) {
            StatusChip(text = "ELIGIBLE", fg = SuccessFg, bg = SuccessBg)
        } else {
            Text(
                text = row.reasons.firstOrNull() ?: "not eligible",
                fontSize = 10.5.sp,
                color = WarnFg
            )
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Column {
        Text(text = value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text(text = label, fontSize = 10.5.sp, color = Muted)
    }
}

// ---- priority -------------------------------------------------------------

@Composable
private fun PriorityCard(profile: VillageProfile?, onEdit: () -> Unit) {
    SurfacePanel {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text(
                text = "Upgrade priority",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (profile == null) {
                    "No active profile."
                } else if (profile.priorityOrder.isEmpty()) {
                    "Strategy only: the cheapest eligible level is chosen first."
                } else {
                    "Pinned order: " + profile.priorityOrder.joinToString(" â†’ ") { "L$it" }
                },
                fontSize = 12.sp,
                color = Ink
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Priority reorders eligible levels. It never makes an unreadable or " +
                    "unaffordable row tappable, and it never overrides the builder block.",
                fontSize = 10.5.sp,
                color = Muted
            )
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = onEdit,
                enabled = profile != null,
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
            ) {
                Text(text = "Set priority order", fontSize = 12.sp, color = Ink)
            }
        }
    }
}

// ---- plan -----------------------------------------------------------------

@Composable
private fun PlanPreviewCard(
    ui: VillagePlannerViewModel.UiState,
    viewModel: VillagePlannerViewModel,
) {
    SurfacePanel {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text(
                text = "Read-only plan preview",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Ink
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = viewModel.dryRunDecision(ui),
                fontSize = 13.sp,
                color = Ink
            )

            Spacer(Modifier.height(10.dp))
            StatusPanel(
                text = "Builders: unknown (no validated builder reading). Upgrades are blocked; " +
                    "this screen never taps a wall, confirms a dialog or spends currency.",
                fg = WarnFg,
                bg = WarnBg
            )

            val notes = ui.plan?.notes.orEmpty().take(3)
            if (notes.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                notes.forEach { note ->
                    Text(
                        text = "â€¢ $note",
                        fontSize = 10.5.sp,
                        color = Muted,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SafetyFooter() {
    Text(
        text = "Safety: wall tapping stays OFF. Unknown or stale evidence never authorizes " +
            "an upgrade, and no unattended gameplay is started from the planner.",
        fontSize = 10.5.sp,
        color = Muted,
        modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp)
    )
}

// ---- dialogs --------------------------------------------------------------

@Composable
private fun ImportDialog(
    onDismiss: () -> Unit,
    onPickFile: () -> Unit,
    onImport: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = {
            Text(text = "Import village JSON", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "Paste a Clash of Clans profile export, or pick a .json file. The export's " +
                        "player tag becomes the account identity and the original text is kept verbatim.",
                    fontSize = 12.sp,
                    color = Muted
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(text = "Export JSON") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 130.dp, max = 240.dp),
                    minLines = 5,
                    maxLines = 10,
                    textStyle = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onPickFile,
                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(text = "Choose JSON fileâ€¦", fontSize = 12.sp, color = Ink)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (text.isNotBlank()) onImport(text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Import", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Cancel", fontSize = 13.sp)
            }
        }
    )
}

@Composable
private fun RenameDialog(
    profile: VillageProfile,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var name by remember(profile.tag) { mutableStateOf(profile.displayName.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = {
            Text(text = "Rename account", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "A name is only a label. The identity stays ${profile.tag}.",
                    fontSize = 12.sp,
                    color = Muted
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(text = "Account name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name) },
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Save", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Cancel", fontSize = 13.sp)
            }
        }
    )
}

@Composable
private fun DeleteDialog(
    profile: VillageProfile,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = {
            Text(text = "Delete ${profile.label}?", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "This removes ${profile.tag}, its imported inventory, priority order, " +
                        "upgrade history and verification. The player tag cannot be restored " +
                        "without importing the export again.",
                    fontSize = 12.sp,
                    color = Muted
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "The scan report itself is kept (read-only diagnostics) but will no " +
                        "longer be applied to any profile.",
                    fontSize = 11.sp,
                    color = Muted
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDelete,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Delete", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DangerFg)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Cancel", fontSize = 13.sp)
            }
        }
    )
}

@Composable
private fun PriorityDialog(
    profile: VillageProfile,
    onDismiss: () -> Unit,
    onSave: (List<Int>) -> Unit,
    onClear: () -> Unit,
) {
    var text by remember(profile.tag) {
        mutableStateOf(profile.priorityOrder.joinToString(","))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = {
            Text(text = "Priority order", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Wall levels in priority order, comma-separated (for example 13,14,15). " +
                        "Only levels that are eligible after the scan can move; unreadable prices " +
                        "stay blocked.",
                    fontSize = 12.sp,
                    color = Muted
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(text = "Level order") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val order = text.split(",", " ")
                        .mapNotNull { it.trim().toIntOrNull() }
                    onSave(order)
                },
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Apply", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = onClear,
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Text(text = "Clear", fontSize = 13.sp, color = DangerFg)
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Text(text = "Cancel", fontSize = 13.sp)
                }
            }
        }
    )
}

@Composable
private fun EditJsonDialog(
    profile: VillageProfile,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(profile.tag) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = {
            Text(text = "Replace export JSON", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "Paste a newer export for ${profile.tag}. A document containing a " +
                        "different player tag is refused, so editing cannot retarget another " +
                        "account. Priority and history are kept; progress resets to the new export.",
                    fontSize = 12.sp,
                    color = Muted
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(text = "Replacement JSON") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 130.dp, max = 250.dp),
                    minLines = 5,
                    maxLines = 10,
                    textStyle = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { text = profile.originalJson },
                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp)
                ) {
                    Text(text = "Load current JSON", fontSize = 12.sp, color = Ink)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (text.isNotBlank()) onSave(text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Replace", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text(text = "Cancel", fontSize = 13.sp)
            }
        }
    )
}

// ---- small building blocks ------------------------------------------------

@Composable
private fun SurfacePanel(
    color: Color = Panel,
    border: Color = PanelBorder,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = color),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, border)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(color)
        ) {
            content()
        }
    }
}

@Composable
private fun StatusChip(text: String, fg: Color, bg: Color) {
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StatusPanel(text: String, fg: Color, bg: Color) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(text = text, fontSize = 11.5.sp, color = fg)
    }
}

// ---- formatting -----------------------------------------------------------

private const val MAX_INVENTORY_ROWS = 10

private fun prioritySummary(order: List<Int>): String =
    if (order.isEmpty()) "strategy" else order.joinToString("â†’") { "L$it" }

private fun compact(value: Long): String = when {
    value >= 1_000_000_000L -> "${trim(value / 1_000_000_000.0)}B"
    value >= 1_000_000L -> "${trim(value / 1_000_000.0)}M"
    value >= 1_000L -> "${trim(value / 1_000.0)}K"
    else -> value.toString()
}

private fun trim(value: Double): String {
    val rounded = Math.round(value * 10.0) / 10.0
    return if (rounded % 1.0 == 0.0) rounded.toLong().toString()
    else String.format(Locale.US, "%.1f", rounded)
}

private fun formatDate(atMillis: Long): String =
    if (atMillis <= 0L) "unknown"
    else SimpleDateFormat("d MMM", Locale.US).format(Date(atMillis))

private fun formatTime(atMillis: Long): String =
    if (atMillis <= 0L) "unknown time"
    else SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(atMillis))
