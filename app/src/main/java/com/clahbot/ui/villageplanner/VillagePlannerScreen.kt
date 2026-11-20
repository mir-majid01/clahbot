package com.clahbot.ui.villageplanner

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clahbot.R
import com.clahbot.data.SettingsStore
import com.clahbot.ui.design.Ds
import com.clahbot.ui.theme.AutoClashTheme
import com.clahbot.walls.village.VillageProfileRepository
import kotlinx.coroutines.launch

@Composable
fun VillagePlannerScreen(
    viewModel: VillagePlannerViewModel,
    onClose: () -> Unit,
    onPublishScan: (reportJson: String) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui = viewModel.ui.collectAsState()
    val settings by SettingsStore.get(context).settings.collectAsState()

    var showImportDialog by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var showDeleteConfirm by remember { mutableStateOf<String?>(null) }
    var showPriorityDialog by remember { mutableStateOf<String?>(null) }
    var priorityText by remember { mutableStateOf("") }

    AutoClashTheme(settings.theme) {
        Scaffold(containerColor = Color(Ds.BACKDROP)) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Village Planner",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(Ds.TEXT)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { onClose() }) {
                            Text(text = "Close", fontSize = 12.sp)
                        }
                        Button(
                            onClick = { showImportDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(Ds.ACCENT))
                        ) {
                            Text(text = "Import JSON", fontSize = 12.sp)
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                Text(
                    text = "Saved accounts",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.TEXT)
                )
                Spacer(Modifier.height(8.dp))

                if (ui.value.profiles.isEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(Ds.PANEL))
                    ) {
                        Text(
                            text = "No imported village profiles. Import a Clash export JSON to begin.",
                            fontSize = 12.sp,
                            color = Color(Ds.MUTED),
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(items = ui.value.profiles, key = { it.tag }) { profile ->
                            val isActive = profile.tag == ui.value.activeTag
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { scope.launch { viewModel.selectProfile(profile.tag) } },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isActive) Color(Ds.SELECTED_ROW) else Color(Ds.PANEL)
                                ),
                                shape = RoundedCornerShape(Ds.RADIUS_CARD)
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            text = profile.tag,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(Ds.TEXT)
                                        )
                                        if (isActive) {
                                            Text(
                                                text = "ACTIVE",
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(Ds.SUCCESS)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Row(modifier = Modifier.fillMaxWidth()) {
                                        Text(
                                            text = "TH${profile.village.townHallLevel ?: "?"} · " +
                                                "${profile.village.totalWallCount} walls",
                                            fontSize = 11.sp,
                                            color = Color(Ds.MUTED)
                                        )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            text = "Tag verification: ${ui.value.verification?.detail ?: "pending"}",
                                            fontSize = 10.sp,
                                            color = if (ui.value.verification?.authorizesSession == true) Color(Ds.SUCCESS) else Color(Ds.WARN)
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            TextButton(onClick = { viewModel.copyToClipboard(profile.tag, context) }) {
                                                Text(text = "Copy tag", fontSize = 10.sp)
                                            }
                                            TextButton(onClick = { showDeleteConfirm = profile.tag }) {
                                                Text(text = "Delete", fontSize = 10.sp, color = Color(Ds.DANGER_TEXT))
                                            }
                                            TextButton(onClick = { showPriorityDialog = profile.tag }) {
                                                Text(text = "Priority", fontSize = 10.sp)
                                            }
                                        }
                                    }
                                    if (ui.value.importError != null) {
                                        Text(
                                            text = ui.value.importError ?: "",
                                            fontSize = 10.sp,
                                            color = Color(Ds.DANGER_TEXT),
                                            modifier = Modifier.padding(top = 4.dp)
                                        )
                                    }
                                    if (ui.value.importSuccess != null) {
                                        Text(
                                            text = ui.value.importSuccess ?: "",
                                            fontSize = 10.sp,
                                            color = Color(Ds.SUCCESS),
                                            modifier = Modifier.padding(top = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Text(
                    text = "Account verification",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.TEXT)
                )
                Spacer(Modifier.height(8.dp))
                val canRun = viewModel.canRunScan
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(Ds.PANEL))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                text = "Active account: ${ui.value.activeTag ?: "(none selected)"}",
                                fontSize = 13.sp,
                                color = Color(Ds.TEXT)
                            )
                            Text(
                                text = if (canRun) "Verified — scan authorized" else "Not verified — scan blocked",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (canRun) Color(Ds.SUCCESS) else Color(Ds.WARN)
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "The active profile must be verified (OCR tag match or manual " +
                                "confirmation) before a live scan can be published.",
                            fontSize = 10.5.sp,
                            color = Color(Ds.MUTED)
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                Text(
                    text = "Wall inventory",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.TEXT)
                )
                Spacer(Modifier.height(8.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(Ds.PANEL))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(text = "Pending pieces", fontSize = 13.sp, color = Color(Ds.TEXT))
                            Text(
                                text = "${viewModel.pendingWallCount}",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(Ds.WARN)
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(text = "Maxed pieces", fontSize = 13.sp, color = Color(Ds.TEXT))
                            Text(
                                text = "${viewModel.maxedWallCount}",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(Ds.MUTED)
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = viewModel.builderLine,
                            fontSize = 11.5.sp,
                            color = Color(Ds.WARN),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                Text(
                    text = "Dry-run plan",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.TEXT)
                )
                Spacer(Modifier.height(8.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(Ds.PANEL))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = viewModel.dryRunDecision(),
                            fontSize = 12.5.sp,
                            color = Color(Ds.TEXT),
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        if (ui.value.scanReport != null) {
                            Text(
                                text = "Last scan: ${ui.value.scanReport}",
                                fontSize = 10.5.sp,
                                color = Color(Ds.MUTED)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(24.dp))
            }
        }

        if (showImportDialog) {
            AlertDialog(
                onDismissRequest = { showImportDialog = false },
                title = { Text(text = "Import village JSON", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                text = {
                    Column(modifier = Modifier.width(320.dp)) {
                        Text(
                            text = "Paste a Clash of Clans export JSON (profile export). " +
                                "The player tag becomes the account identity.",
                            fontSize = 11.sp,
                            color = Color(Ds.MUTED)
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = importText,
                            onValueChange = { newText -> importText = newText },
                            label = { Text(text = "Export JSON") },
                            modifier = Modifier.fillMaxWidth().height(120.dp),
                            singleLine = false,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text)
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (importText.isNotBlank()) {
                                scope.launch { viewModel.importJson(importText) }
                                importText = ""
                                showImportDialog = false
                            }
                        }
                    ) { Text(text = "Import") }
                },
                dismissButton = {
                    TextButton(onClick = { showImportDialog = false; importText = "" }) { Text(text = "Cancel") }
                }
            )
        }

        if (showDeleteConfirm != null) {
            val tag = showDeleteConfirm!!
            AlertDialog(
                onDismissRequest = { showDeleteConfirm = null },
                title = { Text(text = "Delete profile?", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                text = { Text(text = "This disables profile $tag until re-imported.", fontSize = 12.sp, color = Color(Ds.MUTED)) },
                confirmButton = {
                    TextButton(onClick = { scope.launch { viewModel.deleteProfile(tag) }; showDeleteConfirm = null }) {
                        Text(text = "Disable", color = Color(Ds.DANGER_TEXT))
                    }
                },
                dismissButton = { TextButton(onClick = { showDeleteConfirm = null }) { Text(text = "Cancel") } }
            )
        }

        if (showPriorityDialog != null) {
            val tag = showPriorityDialog!!
            AlertDialog(
                onDismissRequest = { showPriorityDialog = null },
                title = { Text(text = "Custom wall-level priority", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                text = {
                    Column(modifier = Modifier.width(300.dp)) {
                        Text(
                            text = "Enter wall levels in priority order, comma-separated (e.g. 13,14,15). " +
                                "Empty = strategy-only ordering.",
                            fontSize = 11.sp,
                            color = Color(Ds.MUTED)
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = priorityText,
                            onValueChange = { newText -> priorityText = newText },
                            label = { Text(text = "Level order") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val order = priorityText.split(",").map { it.trim().toIntOrNull() }.filterNotNull()
                        scope.launch { viewModel.setPriorityOrder(tag, order) }
                        priorityText = ""
                        showPriorityDialog = null
                    }) { Text(text = "Apply") }
                },
                dismissButton = { TextButton(onClick = { priorityText = ""; showPriorityDialog = null }) { Text(text = "Cancel") } }
            )
        }
    }
}
