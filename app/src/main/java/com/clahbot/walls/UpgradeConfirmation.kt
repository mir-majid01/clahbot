package com.clahbot.walls

import com.clahbot.ocr.NumberParser
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import kotlin.math.abs

/**
 * Validates the wall upgrade confirmation dialog against the candidate the user
 * selected (PRD §3.4, §10). It confirms only when the dialog's title level, the
 * CONFIRM button's **discounted** price and the resource icon all match the
 * expected candidate. Anything premium, short of resources, ambiguous or
 * mismatched is a safe stop — it never chooses a wall itself; it only checks the
 * one already chosen by the user's priority.
 */
object UpgradeConfirmation {

    sealed interface Result {
        data class Confirm(
            val level: Int,
            val price: Long,
            val currency: String,
            /** The dialog's own price line, so the balance read can exclude it. */
            val priceBox: OcrBox? = null,
            /** Clickable button bounds for the validated Gold/Elixir Upgrade or Confirm button. */
            val buttonBox: OcrBox? = null,
            /** True when validated against Clash's bottom-left selected-wall action dock. */
            val isSelectedWallDock: Boolean = false,
            /** Current level of the selected wall when shown on the dock (e.g., 15 -> next 16). */
            val currentLevel: Int? = null,
            /** Next upgrade level targeted by this upgrade. */
            val nextUpgradeLevel: Int = level,
        ) : Result
        data class Refuse(val reason: String) : Result
    }

    private val LEVEL = Regex("level(\\d{1,3})")
    private val DOCK_WALL_LEVEL = Regex("(?:wall)?level(\\d{1,3})")
    private val DOCK_BULK_COUNT = Regex("level\\d{1,3}x\\d+")

    fun validate(
        lines: List<OcrLine>,
        expected: WallCandidate,
        currencyAt: (OcrBox) -> String? = { null }
    ): Result {
        if (lines.isEmpty()) return Result.Refuse("no dialog text")

        // 1. Never purchase, free busy builders with Gems, or confirm bulk multi-wall selection.
        for (line in lines) {
            if (AutoWallsSafety.isInsufficientResources(line.text)) {
                return Result.Refuse("insufficient resources")
            }
            if (AutoWallsSafety.isBuildersBusyPrompt(line.text)) {
                return Result.Refuse("builders busy: ${line.text.trim()}")
            }
            val normalized = AutoWallsSafety.normalize(line.text)
            if (AutoWallsSafety.isBulkWallSelection(line.text) || DOCK_BULK_COUNT.containsMatchIn(normalized)) {
                return Result.Refuse("multi-wall bulk selection is disabled: ${line.text.trim()}")
            }
            if (AutoWallsSafety.isPremiumControl(line.text)) {
                return Result.Refuse("premium control: ${line.text.trim()}")
            }
        }

        // 2a. Classic confirmation modal: "Upgrade Wall to Level N?" + "CONFIRM" + price.
        val title = lines.firstOrNull {
            val t = AutoWallsSafety.normalize(it.text)
            t.contains("upgradewall") || (t.contains("upgrade") && t.contains("wall"))
        }
        if (title != null) {
            return validateClassicModal(lines, title, expected, currencyAt)
        }

        // 2b. Live Clash selected-wall action dock shown immediately after tapping a wall row:
        // "Wall (Level L)" with bottom "Upgrade" buttons (Gold / Elixir / Wall Ring), where
        // the list row's badge N is the target level (L -> N, so L == expected.level - 1) or
        // current level (L == expected.level).
        return validateSelectedWallDock(lines, expected, currencyAt)
    }

    private fun validateClassicModal(
        lines: List<OcrLine>,
        title: OcrLine,
        expected: WallCandidate,
        currencyAt: (OcrBox) -> String?,
    ): Result {
        val level = LEVEL.find(AutoWallsSafety.normalize(title.text))?.groupValues?.get(1)?.toIntOrNull()
            ?: return Result.Refuse("level not readable")
        if (level != expected.level) {
            return Result.Refuse("level mismatch: dialog $level vs ${expected.level}")
        }

        // Discounted CONFIRM price = the numeric line nearest the CONFIRM caption.
        val confirm = lines.firstOrNull { AutoWallsSafety.normalize(it.text).contains("confirm") }
            ?: return Result.Refuse("no confirm button")
        val priceLine = nearestNumberLine(lines, confirm)
            ?: return Result.Refuse("confirm price not readable")
        val price = NumberParser.parseBalance(priceLine.text)
            ?: return Result.Refuse("confirm price not readable")
        if (price != expected.price) {
            return Result.Refuse("cost mismatch: dialog $price vs ${expected.price}")
        }

        // Resource must be the expected gold/elixir (never gem/ring/unknown).
        val currency = priceLine.box?.let(currencyAt) ?: return Result.Refuse("currency not readable")
        if (currency != "gold" && currency != "elixir") {
            return Result.Refuse("non-standard currency: $currency")
        }
        if (currency != expected.currency) {
            return Result.Refuse("currency mismatch: $currency vs ${expected.currency}")
        }

        return Result.Confirm(
            level = level,
            price = price,
            currency = currency,
            priceBox = priceLine.box,
            buttonBox = confirm.box,
            isSelectedWallDock = false,
            currentLevel = (level - 1).takeIf { it > 0 },
            nextUpgradeLevel = level,
        )
    }

    private fun validateSelectedWallDock(
        lines: List<OcrLine>,
        expected: WallCandidate,
        currencyAt: (OcrBox) -> String?,
    ): Result {
        // Exclude any "Upgrade" text inside the still-open right-hand Buildings & Heroes panel.
        val panelHeader = lines.firstOrNull {
            val t = AutoWallsSafety.normalize(it.text)
            t.contains("buildings") && (t.contains("heroes") || t.contains("upgrades")) ||
                WallMenu.looksLikeBuildingsPart(it.text)
        }
        val panelLeft = panelHeader?.box?.left

        val dockLevel = findDockWallLevel(lines, panelLeft)
            ?: return Result.Refuse("not a wall upgrade dialog")
        if (dockLevel != expected.level && dockLevel != expected.level - 1) {
            return Result.Refuse("level mismatch: dock level $dockLevel vs ${expected.level}")
        }

        // Only consider bottom-dock "Upgrade" buttons (never Info, Select Row, Upgrade More,
        // nor anything inside the right-hand Buildings & Heroes panel).
        val bulkOrInfoBoxes = lines.mapNotNull { line ->
            val n = AutoWallsSafety.normalize(line.text)
            if (n.contains("selectrow") || n.contains("upgrademore") || n == "info" || n == "more") {
                line.box
            } else {
                null
            }
        }
        val upgradeButtons = lines.filter { line ->
            val box = line.box
            val n = AutoWallsSafety.normalize(line.text)
            n == "upgrade" &&
                (panelLeft == null || box == null || box.centerX < panelLeft) &&
                bulkOrInfoBoxes.none { skip -> box != null && abs(box.centerX - skip.centerX) <= 40 && box.centerY <= skip.bottom }
        }
        if (upgradeButtons.isEmpty()) {
            return Result.Refuse("no confirm or upgrade button")
        }

        data class DockOption(
            val button: OcrLine,
            val priceLine: OcrLine,
            val price: Long,
            val currency: String?,
            val isRingCandidate: Boolean,
        )

        val options = upgradeButtons.mapNotNull { button ->
            val priceLine = dockPriceForButton(lines, button, panelLeft) ?: return@mapNotNull null
            val price = NumberParser.parseBalance(priceLine.text) ?: return@mapNotNull null
            val currency = priceLine.box?.let(currencyAt)
            // Small ring count (e.g. "4") when price >= 1000 is Wall Ring, never Gold/Elixir.
            val ringLike = (currency == "ring" || currency == "wallring" || (currency == null && price < 1_000L && expected.price >= 1_000L))
            DockOption(button, priceLine, price, currency, ringLike)
        }
        if (options.isEmpty()) {
            return Result.Refuse("confirm price not readable")
        }

        val resourceOptions = options.filter { !it.isRingCandidate }
        val matchingCurrency = resourceOptions.firstOrNull { it.currency == expected.currency }
        if (matchingCurrency == null) {
            val classified = resourceOptions.firstOrNull { it.currency == "gold" || it.currency == "elixir" }
                ?: return Result.Refuse(
                    if (options.any { it.isRingCandidate } && resourceOptions.isEmpty()) {
                        "non-standard currency: wall ring only"
                    } else {
                        "currency not readable"
                    }
                )
            return Result.Refuse("currency mismatch: ${classified.currency} vs ${expected.currency}")
        }
        if (matchingCurrency.price != expected.price) {
            return Result.Refuse("cost mismatch: dock ${matchingCurrency.price} vs ${expected.price}")
        }
        val currentLvl = if (dockLevel == expected.level - 1) dockLevel else (expected.level - 1).takeIf { it > 0 }
        return Result.Confirm(
            level = dockLevel,
            price = matchingCurrency.price,
            currency = matchingCurrency.currency!!,
            priceBox = matchingCurrency.priceLine.box,
            buttonBox = matchingCurrency.button.box,
            isSelectedWallDock = true,
            currentLevel = currentLvl,
            nextUpgradeLevel = expected.level,
        )
    }

    /**
     * Reads the selected-wall level from either:
     *  - a single-line caption like `"Wall (Level 15)"` or `"Wall Level 15"`, OR
     *  - Clash's two-line floating tooltip (`"Wall"` above `"Level 15"` left of [panelLeft]),
     *    seen on real device frames when bright village structures interrupt the lower caption.
     */
    private fun findDockWallLevel(lines: List<OcrLine>, panelLeft: Int?): Int? {
        val leftLines = lines.filter { line ->
            val box = line.box
            panelLeft == null || box == null || box.centerX < panelLeft
        }
        // 1. Direct single-line match: "Wall (Level 15)" / "Wall Level 15".
        for (line in leftLines) {
            val t = AutoWallsSafety.normalize(line.text)
            if (t.contains("wall") && !t.contains("walls") && !t.startsWith("wallx")) {
                DOCK_WALL_LEVEL.find(t)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            }
        }
        // 2. Spatially paired stacked lines: "Wall" + "Level 15".
        val wallLabels = leftLines.filter { line ->
            val t = AutoWallsSafety.normalize(line.text)
            (t == "wall" || t == "wa11" || t == "wa1l" || t == "wal1") && line.box != null
        }
        val levelLabels = leftLines.mapNotNull { line ->
            val box = line.box ?: return@mapNotNull null
            val t = AutoWallsSafety.normalize(line.text)
            val m = STANDALONE_LEVEL.matchEntire(t) ?: return@mapNotNull null
            val lvl = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            Triple(line, box, lvl)
        }
        for (wLine in wallLabels) {
            val wb = wLine.box!!
            val match = levelLabels.firstOrNull { (_, lb, _) ->
                val dx = abs(wb.centerX - lb.centerX)
                val verticalGap = lb.top - wb.bottom
                val maxDx = maxOf(wb.width, lb.width, 160)
                val maxGap = maxOf(wb.height, lb.height, 24) * 3
                dx <= maxDx && verticalGap in (-maxGap)..maxGap
            }
            if (match != null) return match.third
        }
        return null
    }

    private val STANDALONE_LEVEL = Regex("(?:level|lv|lvl)(\\d{1,3})")

    /** Finds the numeric price line printed directly above one dock "Upgrade" button. */
    private fun dockPriceForButton(
        lines: List<OcrLine>,
        button: OcrLine,
        panelLeft: Int?,
    ): OcrLine? {
        val bb = button.box ?: return null
        val maxDx = maxOf(bb.width * 2, 160)
        val maxDy = maxOf(bb.height * 5, 180)
        var best: OcrLine? = null
        var bestDist = Double.MAX_VALUE
        for (line in lines) {
            if (line === button) continue
            val box = line.box ?: continue
            if (panelLeft != null && box.centerX >= panelLeft) continue
            if (NumberParser.parseBalance(line.text) == null) continue
            if (box.centerY >= bb.bottom) continue
            val dy = bb.bottom - box.top
            val dx = abs(box.centerX - bb.centerX)
            if (dx > maxDx || dy > maxDy) continue
            val dist = dx.toDouble() * dx + (bb.centerY - box.centerY).toDouble() * (bb.centerY - box.centerY)
            if (dist < bestDist) {
                bestDist = dist
                best = line
            }
        }
        return best
    }

    /** The numeric line closest to the CONFIRM caption is the button's actual price. */
    private fun nearestNumberLine(lines: List<OcrLine>, confirm: OcrLine): OcrLine? {
        val cb = confirm.box ?: return lines.firstOrNull {
            it !== confirm && it.box != null && NumberParser.parseBalance(it.text) != null
        }
        var best: OcrLine? = null
        var bestDistance = Double.MAX_VALUE
        for (line in lines) {
            if (line === confirm) continue
            val box = line.box ?: continue
            if (NumberParser.parseBalance(line.text) == null) continue
            val dx = abs(box.centerX - cb.centerX).toDouble()
            val dy = abs(box.centerY - cb.centerY).toDouble()
            val distance = dx * dx + dy * dy
            if (distance < bestDistance) {
                bestDistance = distance
                best = line
            }
        }
        return best
    }
}
