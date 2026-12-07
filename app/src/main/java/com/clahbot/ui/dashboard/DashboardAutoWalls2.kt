package com.clahbot.ui.dashboard

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.clahbot.R
import com.clahbot.data.AppEventLog
import com.clahbot.game.GameScreenEngine
import com.clahbot.gesture.GestureAuthority
import com.clahbot.gesture.ScanGate
import com.clahbot.results.AppResultsReader
import com.clahbot.ui.MainActivity
import com.clahbot.ui.design.AcChoiceRow
import com.clahbot.ui.design.AcChip
import com.clahbot.ui.design.AcDisclosureHeader
import com.clahbot.ui.design.AcDivider
import com.clahbot.ui.design.AcKeyValueRow
import com.clahbot.ui.design.AcOption
import com.clahbot.ui.design.AcPrimaryButton
import com.clahbot.ui.design.AcSectionLabel
import com.clahbot.ui.design.AcSegmented
import com.clahbot.ui.design.AcSurface
import com.clahbot.ui.design.AcSwitchRow
import com.clahbot.ui.design.AcTextAction
import com.clahbot.ui.design.AcTone
import com.clahbot.ui.design.Ds
import com.clahbot.walls.AutoWallsConfig
import com.clahbot.walls.AutoWallsDevice
import com.clahbot.walls.AutoWallsDryRun
import com.clahbot.walls.AutoWallsRepository
import com.clahbot.walls.AutoWallsScan
import com.clahbot.walls.AutoWallsScanReport
import com.clahbot.walls.AutoWallsScanner
import com.clahbot.walls.BalanceState
import com.clahbot.walls.ScanOutcome
import com.clahbot.walls.WallBudget
import com.clahbot.walls.WallCurrencyPolicy
import com.clahbot.walls.WallUpgradeMode
import com.clahbot.walls.village.VillageProfileRepository
import com.clahbot.walls.WallCandidate
import com.clahbot.walls.WallCriterion
import com.clahbot.walls.WallCurrency
import com.clahbot.walls.WallPreferredCurrency
import com.clahbot.walls.WallRowState
import com.clahbot.walls.WallSelectionStrategy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val SCAN_DELAY_SECONDS = 12
private const val SCAN_CHANNEL_ID = "auto_walls_scan"
private const val SCAN_NOTIFICATION_ID = 4242

/**
 * Auto Walls screen.
 *
 * Information architecture:
 *  1. Overview — scanner state, latest scan outcome, the one scan action.
 *  2. Upgrade priority — compact five-way selector plus optional custom order.
 *  3. Payment preference — Gold / Elixir / Both.
 *  4. Advanced settings — collapsed by default (OCR confidence, reserves).
 *  5. Scan history — collapsed by default.
 *  6. Safety — one statement instead of repeated warnings.
 *  7. Diagnostics — raw OCR/list detail, only when asked for.
 *
 * Scanner behaviour is unchanged: this file only renders state and forwards the
 * same calls to [AutoWallsScanner], the shared [GestureAuthority] and the
 * repository. `allowTapping` is still owned by the floating controller.
 */
@Composable
fun AcAutoWalls2Section(repository: AutoWallsRepository, scope: CoroutineScope) {
    val context = LocalContext.current
    var config by remember { mutableStateOf(repository.loadConfig()) }
    var report by remember { mutableStateOf(repository.loadScan()) }
    var history by remember { mutableStateOf(repository.history()) }
    var expanded by rememberSaveable { mutableStateOf(true) }
    var advancedOpen by rememberSaveable { mutableStateOf(false) }
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var diagnosticsOpen by rememberSaveable { mutableStateOf(false) }
    var countdown by remember { mutableStateOf(0) }
    var scanning by remember { mutableStateOf(false) }
    // Round 4.4 Stage 7: the clear-history confirmation.
    var showClearHistory by rememberSaveable { mutableStateOf(false) }
    // Reserves live in the trigger state, which already persists them; the card
    // only surfaces them (display-only until execution exists).
    var trigger by remember { mutableStateOf(repository.loadTrigger()) }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    fun persist(next: AutoWallsConfig) {
        config = next
        repository.saveConfig(next)
    }

    fun chooseStrategy(strategy: WallSelectionStrategy) {
        val order = if (strategy == WallSelectionStrategy.CUSTOM &&
            config.selection.customOrder.isEmpty()
        ) {
            listOf(
                WallCriterion.CHEAPEST,
                WallCriterion.HIGHEST_LEVEL,
                WallCriterion.LOWEST_LEVEL
            )
        } else {
            config.selection.customOrder
        }
        persist(config.copy(selection = config.selection.copy(strategy = strategy, customOrder = order)))
    }

    fun moveCriterion(from: Int, to: Int) {
        val order = config.selection.customOrder.ifEmpty { listOf(WallCriterion.CHEAPEST) }
            .toMutableList()
        if (from !in order.indices || to !in order.indices) return
        val moved = order.removeAt(from)
        order.add(to, moved)
        persist(config.copy(selection = config.selection.copy(customOrder = order)))
    }

    /**
     * Saves numeric reserve or cap settings from dashboard spending controls.
     * Optional caps accept blank / 0 to mean "no cap".
     */
    fun updateTriggerConfig(transform: (com.clahbot.walls.WallTriggerConfig) -> com.clahbot.walls.WallTriggerConfig) {
        val next = trigger.copy(config = transform(trigger.config))
        trigger = next
        repository.saveTrigger(next)
    }

    fun parseOptionalAmount(text: String): Long? {
        if (text.isBlank()) return null
        val parsed = AutoWallsDryRun.parseAmount(text)?.coerceAtLeast(0L)
        return parsed?.takeIf { it > 0L }
    }

    fun persistReserve(gold: Boolean, text: String) {
        val amount = (AutoWallsDryRun.parseAmount(text) ?: 0L).coerceAtLeast(0L)
        updateTriggerConfig { cfg ->
            if (gold) cfg.copy(goldReserve = amount) else cfg.copy(elixirReserve = amount)
        }
    }

    /**
     * Round 4.4 Stage 7: clears the scan history and everything derived from
     * the last scan, then refreshes this screen.
     *
     * The configuration (including the currency preference), the trigger
     * settings and the imported village profiles are kept: only the scan
     * history, the last scan report and the retained builder reading go.
     */
    fun clearHistory() {
        val cleared = repository.clearScanHistory()
        report = repository.loadScan()
        history = repository.history()
        AppEventLog.log("auto-walls-2.0 scan history cleared: $cleared")
    }

    fun startScan() {
        if (scanning || countdown > 0) return
        scope.launch {
            for (second in SCAN_DELAY_SECONDS downTo 1) {
                countdown = second
                delay(1_000)
            }
            countdown = 0
            scanning = true
            val result = try {
                // The same read-only scan also feeds the Village Planner when a
                // profile is selected. Evidence is bound to this live-scan
                // session, so a report from an older scan can never become
                // current evidence.
                val planner = VillageProfileRepository.get(context)
                val session = if (planner.state.value.activeTag != null) {
                    planner.beginLiveScanSession()
                } else {
                    null
                }
                // One reader per scan: the OCR engine is warmed for this read and
                // released after, so the card never leaks a recognizer.
                val reader = AppResultsReader(context)
                val scan = try {
                    AutoWallsScanner(
                        repository = repository,
                        // The shared gesture authority: the scan's list scroll
                        // goes through the same single dispatch point as every
                        // other automation surface.
                        device = AutoWallsDevice(
                            GameScreenEngine(),
                            reader,
                            GestureAuthority.shared()
                        ),
                        log = { message -> AppEventLog.log(message) },
                        startedAtMillis = session?.startedAtMillis ?: System.currentTimeMillis(),
                        profileTag = { planner.state.value.activeTag }
                    ).scan()
                } finally {
                    reader.closeAsync()
                }
                if (session != null) {
                    when (val published = planner.publishScan(session, scan)) {
                        is VillageProfileRepository.ScanPublishResult.Rejected ->
                            AppEventLog.log(
                                "auto-walls-2.0: planner evidence rejected: ${published.reason}"
                            )
                        is VillageProfileRepository.ScanPublishResult.Accepted -> Unit
                    }
                }
                scan
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AutoWallsScan.captureFailed(
                    foregroundPackage = null,
                    config = config,
                    detail = "scan failed: ${e.message ?: e.javaClass.simpleName}"
                )
            }
            report = result
            history = repository.history()
            scanning = false
            result?.let { scan ->
                AppEventLog.log(
                    "auto-walls-2.0 dryrun " +
                        AutoWallsDryRun.decide(scan, repository.loadTrigger().config).text
                )
            }
            notifyScanResult(context, result)
        }
    }

    val summary = scanSummary(report)

    AcSurface {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Auto Walls",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.TEXT),
                )
                Text(
                    if (config.enabled) "Scanner enabled" else "Scanner disabled",
                    fontSize = 11.sp,
                    color = Color(Ds.MUTED),
                )
            }
            AcChip(
                text = if (config.enabled) "ON" else "OFF",
                tone = if (config.enabled) AcTone.SUCCESS else AcTone.NEUTRAL,
            )
            Spacer(Modifier.width(6.dp))
            AcTextAction(if (expanded) "Collapse" else "Expand", onClick = { expanded = !expanded })
        }

        if (expanded) {
            Spacer(Modifier.height(10.dp))

            // --- Overview: latest scan outcome -----------------------------------
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
                    .background(summary.tone.bg)
                    .padding(10.dp),
            ) {
                Text(
                    summary.headline,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = summary.tone.fg,
                )
                if (summary.detail.isNotBlank()) {
                    Text(
                        summary.detail,
                        fontSize = 10.sp,
                        color = Color(Ds.MUTED),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (report != null) {
                    Text(
                        "Last scan " + timeFormat.format(Date(report!!.at)) +
                            (report!!.foregroundPackage?.let { " · $it" } ?: ""),
                        fontSize = 9.5.sp,
                        color = Color(Ds.MUTED),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (summary.tone != AcTone.NEUTRAL) {
                    AcTextAction(
                        label = if (diagnosticsOpen) "Hide scan details" else "View scan details",
                        onClick = { diagnosticsOpen = !diagnosticsOpen },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            AcPrimaryButton(
                label = when {
                    countdown > 0 -> "Switch to Clash — scanning in ${countdown}s"
                    scanning -> "Reading the screen…"
                    else -> "Scan screen"
                },
                onClick = { startScan() },
                enabled = countdown == 0 && !scanning,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Scans the screen Clash is showing right now. Nothing is tapped.",
                fontSize = 9.5.sp,
                color = Color(Ds.MUTED),
                modifier = Modifier.padding(top = 5.dp),
            )

            AcDivider()

            // --- Upgrade priority --------------------------------------------------
            AcSectionLabel("UPGRADE PRIORITY")
            AcChoiceRow(
                options = listOf(
                    WallSelectionStrategy.CHEAPEST_FIRST,
                    WallSelectionStrategy.HIGHEST_LEVEL_FIRST,
                    WallSelectionStrategy.LOWEST_LEVEL_FIRST,
                ).map { strategy ->
                    AcOption(
                        label = AutoWallsScan.strategyLabel(strategy),
                        selected = config.selection.strategy == strategy,
                    ) { chooseStrategy(strategy) }
                },
            )
            Spacer(Modifier.height(6.dp))
            AcChoiceRow(
                options = listOf(
                    WallSelectionStrategy.FIRST_IN_LIST,
                    WallSelectionStrategy.CUSTOM,
                ).map { strategy ->
                    AcOption(
                        label = AutoWallsScan.strategyLabel(strategy),
                        selected = config.selection.strategy == strategy,
                    ) { chooseStrategy(strategy) }
                },
            )
            if (config.selection.strategy == WallSelectionStrategy.CUSTOM) {
                Spacer(Modifier.height(6.dp))
                val order = config.selection.customOrder.ifEmpty { listOf(WallCriterion.CHEAPEST) }
                order.forEachIndexed { index, criterion ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "${index + 1}. ${AutoWallsScan.criterionLabel(criterion)}",
                            fontSize = 11.sp,
                            color = Color(Ds.TEXT),
                            modifier = Modifier.weight(1f),
                        )
                        AcTextAction("▲", onClick = {
                            if (index > 0) moveCriterion(index, index - 1)
                        })
                        AcTextAction("▼", onClick = {
                            if (index < order.lastIndex) moveCriterion(index, index + 1)
                        })
                    }
                }
            }

            AcDivider()

            // --- Upgrade Mode -------------------------------------------------------
            AcSectionLabel("UPGRADE MODE")
            AcSegmented(
                options = WallUpgradeMode.entries.map { mode ->
                    AcOption(
                        label = if (mode == WallUpgradeMode.ONE_WALL) "One wall (default)" else mode.label,
                        selected = config.upgradeMode == mode,
                    ) {
                        persist(config.copy(upgradeMode = mode))
                    }
                },
            )
            Text(
                if (config.upgradeMode == WallUpgradeMode.ONE_WALL) {
                    "Upgrades one eligible wall and stops."
                } else {
                    "Upgrades individual walls one by one until reserves, caps, wall limit, or builders stop."
                },
                fontSize = 9.5.sp,
                color = Color(Ds.MUTED),
                modifier = Modifier.padding(top = 3.dp),
            )

            AcDivider()

            // --- Currency Preference ------------------------------------------------
            AcSectionLabel("CURRENCY PREFERENCE")
            val activeCurrencyPolicy = WallCurrencyPolicy.fromSelection(config.selection)
            AcSegmented(
                options = WallCurrencyPolicy.entries.map { policy ->
                    AcOption(
                        label = policy.label,
                        selected = activeCurrencyPolicy == policy,
                    ) {
                        persist(config.copy(selection = policy.toSelectionConfig(config.selection)))
                    }
                },
            )
            if (activeCurrencyPolicy == WallCurrencyPolicy.SMART_SELECTION) {
                Spacer(Modifier.height(6.dp))
                AcSectionLabel("TIE-BREAKER ORDER", "when spendable amounts match")
                AcSegmented(
                    options = WallPreferredCurrency.entries.map { preference ->
                        AcOption(
                            label = preference.label,
                            selected = config.selection.preferredCurrency == preference,
                        ) {
                            persist(
                                config.copy(
                                    selection = config.selection.copy(preferredCurrency = preference)
                                )
                            )
                        }
                    },
                )
            }
            report?.let { scan ->
                val budgetPreview = WallBudget.snapshot(
                    config = config,
                    trigger = trigger.config,
                    counters = com.clahbot.walls.WallCounters.Reading(
                        gold = scan.goldBalance,
                        elixir = scan.elixirBalance,
                        goldStale = scan.goldStale || scan.goldState != BalanceState.READABLE_AND_VERIFIED,
                        elixirStale = scan.elixirStale || scan.elixirState != BalanceState.READABLE_AND_VERIFIED,
                    ),
                )
                Text(
                    budgetPreview.budgetLine(),
                    fontSize = 9.5.sp,
                    color = Color(Ds.LINK),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            AcDivider()

            // --- Resource Protection & Limits ---------------------------------------
            AcSectionLabel("RESOURCE PROTECTION & RUN LIMITS")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReserveField(
                    label = "Min Gold reserve",
                    value = AutoWallsDryRun.formatAmount(trigger.config.goldReserve),
                    onChange = { persistReserve(gold = true, text = it) },
                    modifier = Modifier.weight(1f),
                )
                ReserveField(
                    label = "Min Elixir reserve",
                    value = AutoWallsDryRun.formatAmount(trigger.config.elixirReserve),
                    onChange = { persistReserve(gold = false, text = it) },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(6.dp))
            AcSwitchRow(
                title = "Use all verified resources above reserves",
                subtitle = "Spends all live verified Gold/Elixir down to your reserves (subject to total/wall caps).",
                checked = trigger.config.useAllAvailableAboveReserves,
                onCheckedChange = { checked ->
                    updateTriggerConfig { cfg -> cfg.copy(useAllAvailableAboveReserves = checked) }
                },
            )
            if (!trigger.config.useAllAvailableAboveReserves) {
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ReserveField(
                        label = "Max Gold / run (blank = no cap)",
                        value = trigger.config.maxGoldSpendPerRun?.let { AutoWallsDryRun.formatAmount(it) }.orEmpty(),
                        onChange = { raw ->
                            updateTriggerConfig { cfg -> cfg.copy(maxGoldSpendPerRun = parseOptionalAmount(raw)) }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    ReserveField(
                        label = "Max Elixir / run (blank = no cap)",
                        value = trigger.config.maxElixirSpendPerRun?.let { AutoWallsDryRun.formatAmount(it) }.orEmpty(),
                        onChange = { raw ->
                            updateTriggerConfig { cfg -> cfg.copy(maxElixirSpendPerRun = parseOptionalAmount(raw)) }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReserveField(
                    label = "Max walls / run (blank = no cap)",
                    value = trigger.config.maxUpgradesPerRun?.toString().orEmpty(),
                    onChange = { raw ->
                        val count = raw.trim().toIntOrNull()?.takeIf { it > 0 }
                        updateTriggerConfig { cfg -> cfg.copy(maxUpgradesPerRun = count) }
                    },
                    modifier = Modifier.weight(1f),
                )
                ReserveField(
                    label = "Max total spend / run",
                    value = trigger.config.maxTotalSpendPerRun?.let { AutoWallsDryRun.formatAmount(it) }.orEmpty(),
                    onChange = { raw ->
                        updateTriggerConfig { cfg -> cfg.copy(maxTotalSpendPerRun = parseOptionalAmount(raw)) }
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            AcDivider()

            // --- Safety -------------------------------------------------------------
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Ds.RADIUS_ROW.dp))
                    .background(Color(Ds.SUCCESS_BG))
                    .padding(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "One-click Run AutoClash safety policy",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(Ds.SUCCESS),
                        modifier = Modifier.weight(1f),
                    )
                    AcChip(config.upgradeMode.label.uppercase(Locale.US), AcTone.SUCCESS)
                }
                Text(
                    "Press Run AutoClash in the floating controller to execute your selected policy without " +
                        "a separate manual approval loop. Bulk wall controls, Wall Rings, Gems, and offer " +
                        "purchases are always blocked.",
                    fontSize = 9.5.sp,
                    color = Color(Ds.MUTED),
                    modifier = Modifier.padding(top = 3.dp),
                )
            }

            AcDivider()

            // --- Advanced settings (collapsed by default) ---------------------------
            AcDisclosureHeader(
                title = "Advanced settings",
                summary = "OCR confidence " + AutoWallsScan.confidenceLabel(config.selection.minConfidence),
                expanded = advancedOpen,
                onToggle = { advancedOpen = !advancedOpen },
            )
            AnimatedVisibility(
                visible = advancedOpen,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Minimum OCR confidence",
                            fontSize = 11.sp,
                            color = Color(Ds.TEXT),
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            AutoWallsScan.confidenceLabel(config.selection.minConfidence),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(Ds.LINK),
                        )
                    }
                    Slider(
                        value = config.selection.minConfidence.coerceIn(0.3f, 1f),
                        onValueChange = { value ->
                            config = config.copy(
                                selection = config.selection.copy(
                                    minConfidence = snapConfidence(value)
                                )
                            )
                        },
                        onValueChangeFinished = { repository.saveConfig(config) },
                        valueRange = 0.3f..1f,
                        steps = 13,
                        colors = SliderDefaults.colors(
                            thumbColor = Color(Ds.ACCENT),
                            activeTrackColor = Color(Ds.ACCENT),
                            inactiveTrackColor = Color(Ds.BUTTON)
                        )
                    )
                }
            }

            AcDivider()

            // --- Scan history (collapsed by default) --------------------------------
            AcDisclosureHeader(
                title = "Scan history",
                summary = if (history.isEmpty()) "No runs recorded" else "${history.size} recorded outcome(s)",
                expanded = historyOpen,
                onToggle = { historyOpen = !historyOpen },
            )
            AnimatedVisibility(
                visible = historyOpen,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column {
                    if (history.isEmpty()) {
                        Text(
                            "No upgrade history. This build never executes an upgrade.",
                            fontSize = 10.sp,
                            color = Color(Ds.MUTED),
                        )
                    } else {
                        history.take(5).forEach { entry ->
                            Text(
                                timeFormat.format(Date(entry.at)) + " · " + entry.status +
                                    " · L${entry.level} ${currencyText(entry.currency)} " +
                                    AutoWallsScan.priceLabel(entry.price) +
                                    if (entry.detail.isBlank()) "" else " · ${entry.detail}",
                                fontSize = 10.sp,
                                color = Color(Ds.MUTED),
                                modifier = Modifier.padding(vertical = 1.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    // Round 4.4 Stage 7: the scan history can be cleared here
                    // as well as in the floating controller. It asks first and
                    // it is locked while a scan is actually running.
                    val clearingLocked = scanning || ScanGate.isActive()
                    AcTextAction(
                        label = if (clearingLocked) {
                            "Clear scan history - a scan is running"
                        } else {
                            "Clear scan history"
                        },
                        enabled = !clearingLocked,
                        destructive = true,
                        onClick = { showClearHistory = true },
                    )
                }
            }

            // --- Diagnostics (raw values only, never the default view) ---------------
            if (report != null) {
                AcDivider()
                AcDisclosureHeader(
                    title = "Diagnostics",
                    summary = "Frame, OCR lines, rows and dry-run detail",
                    expanded = diagnosticsOpen,
                    onToggle = { diagnosticsOpen = !diagnosticsOpen },
                )
                AnimatedVisibility(
                    visible = diagnosticsOpen,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    Column {
                        report?.let { scan ->
                            AcKeyValueRow(
                                "Captured",
                                if (scan.captured) "${scan.frameWidth}×${scan.frameHeight}" else "no frame",
                            )
                            AcKeyValueRow("OCR lines", scan.lineCount.toString())
                            AcKeyValueRow("Screen state", scan.screenState.ifBlank { "unknown" })
                            AcKeyValueRow("List views", "${scan.viewports}")
                            AcKeyValueRow(
                                "Bottom",
                                if (scan.bottomReached) "confirmed" else "not confirmed",
                                if (scan.bottomReached) AcTone.SUCCESS else AcTone.WARN,
                            )
                            balancesText(scan)?.let { balances ->
                                Text(
                                    balances,
                                    fontSize = 10.sp,
                                    color = Color(Ds.TEXT),
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                            val decision = AutoWallsDryRun.decide(scan, trigger.config)
                            Text(
                                "Dry run (no tap): " + decision.text,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (decision.wouldUpgrade) Color(Ds.SUCCESS) else Color(Ds.WARN),
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            scan.reason?.let { reason ->
                                Text(
                                    reason,
                                    fontSize = 10.sp,
                                    color = Color(Ds.WARN),
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            scan.candidates.take(10).forEach { candidate ->
                                Ac2ReportRow(
                                    candidate = candidate,
                                    selected = candidate.id == scan.selected?.id,
                                    minConfidence = scan.minConfidence,
                                )
                            }
                            if (scan.candidates.size > 10) {
                                Text(
                                    "+${scan.candidates.size - 10} more row(s) in the event log",
                                    fontSize = 9.5.sp,
                                    color = Color(Ds.MUTED),
                                )
                            }
                            scan.selected?.let { selected ->
                                Text(
                                    "Would select: L${selected.level} · " +
                                        "${currencyText(selected.currency)} · " +
                                        AutoWallsScan.priceLabel(selected.price),
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(Ds.SUCCESS),
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Round 4.4 Stage 7: the clear-history confirmation. Nothing is removed
    // before the user agrees.
    if (showClearHistory) {
        AlertDialog(
            onDismissRequest = { showClearHistory = false },
            title = { Text("Clear scan history?") },
            text = {
                Text(
                    "This removes the last scan, its wall rows and the recorded outcomes. " +
                        "Your imported village, preferences, currency settings and macro data " +
                        "are kept.",
                    fontSize = 12.sp,
                    color = Color(Ds.MUTED),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearHistory = false
                    clearHistory()
                }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistory = false }) { Text("Cancel") }
            },
        )
    }
}

private fun snapConfidence(value: Float): Float =
    ((value / 0.05f).roundToInt() * 0.05f).coerceIn(0.3f, 1f)

/** Semantic one-line result used by the overview card. */
private fun scanSummary(report: AutoWallsScanReport?): ScanResult {
    if (report == null) {
        return ScanResult(
            "No scan yet",
            "Open the wall list in Clash, then tap Scan screen.",
            AcTone.NEUTRAL,
        )
    }
    val rows = report.candidates.size
    if (!report.captured) {
        return ScanResult(
            "Scan failed — screen not captured",
            report.reason ?: "The screen could not be read.",
            AcTone.DANGER,
        )
    }
    if (report.viewports <= 0) {
        return ScanResult(
            "Scan failed — wall list not detected",
            report.reason ?: "No wall row was readable on that screen.",
            AcTone.DANGER,
        )
    }
    if (rows == 0) {
        val headline = if (report.outcome == ScanOutcome.VERIFIED_EMPTY) {
            "Open menu scanned (${report.viewports} view(s)) — no walls in list"
        } else {
            "Open menu visible — no walls in ${report.viewports} scanned viewport(s)"
        }
        return ScanResult(
            headline,
            report.scanNote?.takeIf { it.isNotBlank() } ?: report.reason.orEmpty(),
            AcTone.WARN,
        )
    }
    val pieces = report.candidates.sumOf { it.count ?: 0 }
    val counts = "$rows row(s) · ${report.identifiedRows} identified · " +
        "${report.partialRows} partial · ${report.uncertainRows} uncertain"
    if (!report.bottomReached) {
        return ScanResult(
            "Scan incomplete — bottom not confirmed",
            counts + (report.scanNote?.let { " · $it" } ?: ""),
            AcTone.WARN,
        )
    }
    return ScanResult(
        "Scan completed — $pieces wall piece(s) detected",
        counts,
        AcTone.SUCCESS,
    )
}

private data class ScanResult(val headline: String, val detail: String, val tone: AcTone)

@Composable
private fun ReserveField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 10.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color(Ds.TEXT),
            unfocusedTextColor = Color(Ds.TEXT),
            focusedBorderColor = Color(Ds.ACCENT),
            unfocusedBorderColor = Color(Ds.PANEL_BORDER)
        ),
        modifier = modifier,
    )
}

/** One line per readable counter: the balance and the walls it could pay for when verified. */
private fun balancesText(scan: AutoWallsScanReport): String? {
    val parts = buildList {
        scan.goldBalance?.let {
            val verified = !scan.goldStale && scan.goldState == BalanceState.READABLE_AND_VERIFIED
            val suffix = if (verified && scan.affordableGold != null) {
                " -> ${scan.affordableGold} walls"
            } else {
                " (${scan.goldState.label})"
            }
            add("Gold ${AutoWallsScan.priceLabel(it)}$suffix")
        }
        scan.elixirBalance?.let {
            val verified = !scan.elixirStale && scan.elixirState == BalanceState.READABLE_AND_VERIFIED
            val suffix = if (verified && scan.affordableElixir != null) {
                " -> ${scan.affordableElixir} walls"
            } else {
                " (${scan.elixirState.label})"
            }
            add("Elixir ${AutoWallsScan.priceLabel(it)}$suffix")
        }
    }
    return parts.joinToString(" · ").ifEmpty { null }
}

@Composable
private fun Ac2ReportRow(candidate: WallCandidate, selected: Boolean, minConfidence: Float) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(Ds.SELECTED_ROW) else Color.Transparent)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            // Only a fully identified row can show a wall level; a partial or
            // uncertain read says so instead of pretending to be "L0".
            if (candidate.state == WallRowState.IDENTIFIED) {
                "L${candidate.level}"
            } else {
                candidate.state.label
            },
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = if (candidate.state == WallRowState.IDENTIFIED) {
                Color(Ds.TEXT)
            } else {
                Color(Ds.WARN)
            },
            modifier = Modifier.width(62.dp)
        )
        Text(
            currencyText(candidate.currency),
            fontSize = 10.sp,
            color = currencyColor(candidate.currency),
            modifier = Modifier.width(52.dp)
        )
        Text(
            AutoWallsScan.priceLabel(candidate.price),
            fontSize = 10.sp,
            color = Color(Ds.TEXT),
            modifier = Modifier.weight(1f)
        )
        Text(
            "×${candidate.count ?: "?"}",
            fontSize = 10.sp,
            color = Color(Ds.MUTED),
            modifier = Modifier.width(46.dp)
        )
        Text(
            AutoWallsScan.confidenceLabel(candidate.confidence),
            fontSize = 10.sp,
            color = if (candidate.confidence >= minConfidence) Color(Ds.MUTED) else Color(Ds.WARN),
            modifier = Modifier.width(36.dp)
        )
        if (selected) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(Ds.SUCCESS_BG))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    "SELECTED",
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(Ds.SUCCESS)
                )
            }
        }
    }
}

private fun currencyText(currency: String): String = when (currency.lowercase(Locale.US)) {
    "gold" -> "Gold"
    "elixir" -> "Elixir"
    "dark" -> "Dark"
    else -> currency.ifBlank { "?" }
}

private fun currencyColor(currency: String): Color = when (currency.lowercase(Locale.US)) {
    "gold" -> Color(Ds.GOLD)
    "elixir" -> Color(Ds.ELIXIR)
    "dark" -> Color(Ds.DARK_ELIXIR)
    else -> Color(Ds.MUTED)
}

private fun notifyScanResult(context: Context, report: AutoWallsScanReport) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        manager.createNotificationChannel(
            NotificationChannel(
                SCAN_CHANNEL_ID,
                "Auto Walls scans",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Result of a read-only wall-list OCR scan" }
        )
    }
    val selected = report.selected
    val summary = when {
        selected != null -> "Scan done · ${report.candidates.size} rows · would select " +
            "L${selected.level} ${currencyText(selected.currency)} " +
            AutoWallsScan.priceLabel(selected.price)
        report.reason != null -> "Scan done · ${report.reason}"
        else -> "Scan done"
    }
    val open = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    val notification = NotificationCompat.Builder(context, SCAN_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Auto Walls scan")
        .setContentText(summary)
        .setStyle(
            NotificationCompat.BigTextStyle().bigText(
                summary + "\nNo upgrade taps were sent; the list may have been scrolled to inspect it."
            )
        )
        .setContentIntent(open)
        .setAutoCancel(true)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .build()
    NotificationManagerCompat.from(context).notify(SCAN_NOTIFICATION_ID, notification)
}
