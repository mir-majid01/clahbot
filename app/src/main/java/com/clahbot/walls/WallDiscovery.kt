package com.clahbot.walls

import com.clahbot.ocr.NumberParser
import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import kotlin.math.abs

/**
 * Turns a captured frame's OCR lines into wall-upgrade candidates from the
 * Buildings & Heroes list (Auto Walls 2.0 PRD §3.2/§3.3).
 *
 * Only real wall titles are walls. A row is anchored on a title that matches
 * `Wall x N` exactly (after OCR normalization); "Wall Ring", "Wallbreaker",
 * "Wall Wrecker" and a bare "Walls" are explicitly excluded. Nothing is ever
 * inferred from a badge, an icon or a price — a trap row with a price looks
 * exactly like a wall row except for its title, so the title is the identity.
 *
 * Rows are visual rectangles, not label-height bands: every OCR line is first
 * clustered by centre-Y into a visual row, and a wall row can only pair the
 * numbers that share its own rectangle. That is what keeps a neighbouring
 * building's badge and price (the 16,000,000 / 25,000,000 defects) out of a
 * wall.
 *
 * Every discovered row carries one of three states:
 *  - IDENTIFIED — title, level, one price and a currency were all read;
 *  - PARTIAL — the wall row was read but its price or currency is missing;
 *  - UNCERTAIN — the level is unreadable or two price-sized numbers compete.
 * The scan report additionally has a list-failed state (header not detected),
 * which is not a row at all. Only IDENTIFIED rows may be selected.
 *
 * Round 4.4 Stage 1: on the live Buildings & Heroes list a wall row shows only
 * `Wall x N` and a price — there is no level badge at all. The old badge
 * heuristic could therefore pair an unrelated 1–2 digit number (a count, a
 * neighbour's badge, stale OCR) with the row and call it a level. When the
 * caller supplies [levelForQuantity], the level is resolved ONLY from the
 * row's own `x N` quantity against the imported village profile; a quantity
 * that matches no single profile level leaves the row UNCERTAIN. The badge
 * heuristic is used only when no profile resolver is available (tests and
 * profile-less callers), never as a fallback when the resolver says unknown.
 */
object WallDiscovery {

    data class Config(
        val minLevel: Int = 1,
        val maxLevel: Int = MAX_WALL_LEVEL,
        /** Wall upgrades are always at least hundreds of coins; smaller numbers are badges/counts. */
        val minPrice: Long = 100L,
        /** Maximum plausible single Home Village wall upgrade price (rejects icon-digit noise like 40,000,000). */
        val maxPrice: Long = MAX_WALL_UPGRADE_PRICE,
        /**
         * Titles that contain "wall" but are not wall upgrade groups. They are
         * listed explicitly (and documented in the class comment) so a future
         * OCR variant cannot silently become a wall; the strict title regex
         * already rejects them, this is the belt-and-braces guard.
         */
        val excludedTitles: List<String> = listOf(
            "wallring", "wallbreaker", "wallwrecker", "walls"
        )
    )

    fun discover(
        lines: List<OcrLine>,
        frameHeight: Int,
        config: Config = Config(),
        /**
         * Resolves a wall level from the row's own `x N` quantity as an
         * independent cross-check against badge OCR. Disagreement records a
         * conflict and refuses identification rather than overriding the badge.
         */
        levelForQuantity: ((Int) -> Int?)? = null,
        frameWidth: Int = 0,
        cardDividerYs: List<Int> = emptyList(),
        /** Reads the currency of the entry's price from its price box (gold/elixir/dark). */
        currencyAt: (OcrBox) -> String? = { null }
    ): List<WallCandidate> {
        if (frameHeight <= 0) return emptyList()
        val rows = wallRowsOf(lines, config, frameWidth, frameHeight, cardDividerYs)
        return rows.mapIndexedNotNull { index, row ->
            rowCandidate(row, index, config, currencyAt, levelForQuantity, frameWidth)
        }
    }

    /**
     * The fresh tap box for a candidate the user's priority already selected,
     * re-located on the *current* scan (runtime stage 3). The candidate carries
     * no screen coordinate — only its row identity — so the box is rebuilt from
     * the latest lines and refused if that row no longer matches the candidate's
     * level/price/currency. A scroll, list change or stale index therefore never
     * taps the wrong wall; it returns null and the caller re-scans.
     */
    fun tapBox(
        candidate: WallCandidate,
        lines: List<OcrLine>,
        frameHeight: Int,
        config: Config = Config(),
        levelForQuantity: ((Int) -> Int?)? = null,
        frameWidth: Int = 0,
        cardDividerYs: List<Int> = emptyList(),
        currencyAt: (OcrBox) -> String? = { null }
    ): OcrBox? {
        if (frameHeight <= 0) return null
        val discovered = discover(
            lines = lines,
            frameHeight = frameHeight,
            config = config,
            levelForQuantity = levelForQuantity,
            frameWidth = frameWidth,
            cardDividerYs = cardDividerYs,
            currencyAt = currencyAt
        )
        val wallRows = wallRowsOf(lines, config, frameWidth, frameHeight, cardDividerYs)
        val atSameIndex = discovered.getOrNull(candidate.listIndex)
        if (atSameIndex != null && matchesIdentity(atSameIndex, candidate)) {
            return wallRows.getOrNull(candidate.listIndex)?.title?.box
        }
        // When a candidate was merged from an earlier viewport in a scrolled list,
        // its global listIndex can differ from the current viewport slice index.
        // Require a known group count and a single unique identity match before
        // falling back to cross-index matching.
        if (candidate.count == null) return null
        val matchingIndices = discovered.indices.filter { idx ->
            matchesIdentity(discovered[idx], candidate)
        }
        val uniqueIdx = matchingIndices.singleOrNull() ?: return null
        return wallRows.getOrNull(uniqueIdx)?.title?.box
    }

    private fun matchesIdentity(fresh: WallCandidate, expected: WallCandidate): Boolean {
        if (fresh.state != WallRowState.IDENTIFIED) return false
        if (fresh.level != expected.level ||
            fresh.price != expected.price ||
            fresh.currency != expected.currency
        ) {
            return false
        }
        if (expected.count != null && fresh.count != null && fresh.count != expected.count) {
            return false
        }
        return expected.count == null || fresh.count == expected.count
    }

    /**
     * Public identity check for one OCR line: is this a real `Wall x N` title?
     *
     * The screen-phase classifier ([WallScreenPhases]) counts wall rows with
     * the same rule the discovery pass accepts rows by; duplicating the regex
     * there is the exact drift rounds 3.1–3.3 warned about, so this delegates
     * to the private check with the default configuration.
     */
    fun isWallTitleLine(text: String): Boolean = isWallTitle(text, Config())

    /**
     * A wall row whose identity is incomplete, together with the geometry needed
     * to re-read the weak field from the bitmap.
     */
    data class RowGap(
        val title: String,
        val titleBox: OcrBox,
        val needLevel: Boolean,
        val needPrice: Boolean,
        val needCurrency: Boolean
    )

    /**
     * All detected wall rows paired with their bounding title boxes so the
     * device can verify badge OCR with focused high-contrast crops even when
     * the full-frame pass emitted a confused level digit (e.g. `16` vs `18`).
     */
    data class BadgeVerifyTarget(
        val title: String,
        val titleBox: OcrBox,
        val fullFrameLevel: Int?,
        val fullFrameLevelLine: OcrLine?,
    )

    fun badgeVerifyTargets(
        lines: List<OcrLine>,
        frameHeight: Int,
        config: Config = Config(),
        levelForQuantity: ((Int) -> Int?)? = null,
        frameWidth: Int = 0,
        cardDividerYs: List<Int> = emptyList(),
        currencyAt: (OcrBox) -> String? = { null }
    ): List<BadgeVerifyTarget> {
        if (frameHeight <= 0) return emptyList()
        val rows = wallRowsOf(lines, config, frameWidth, frameHeight, cardDividerYs)
        return rows.mapIndexedNotNull { index, row ->
            val titleBox = row.title.box ?: return@mapIndexedNotNull null
            val candidate = rowCandidate(row, index, config, currencyAt, levelForQuantity, frameWidth)
                ?: return@mapIndexedNotNull null
            val count = COUNT.find(row.title.text.lowercase())?.groupValues?.get(1)?.toIntOrNull()
            val numbers = row.lines
                .mapNotNull { line -> NumberParser.parseBalance(line.text)?.let { Num(line, it) } }
                .filter { it.line !== row.title }
            val countFragments = numbers.filter { isCountFragment(it, row.title, count) }
            val pricePool = numbers.filter { n ->
                countFragments.none { it === n } && n.value >= config.minPrice
            }
            val price = pickPrice(pricePool, titleBox)
            val levelLine = pickLevelLine(numbers, countFragments, price, titleBox, config, frameWidth)
            BadgeVerifyTarget(
                title = candidate.title ?: row.title.text,
                titleBox = titleBox,
                fullFrameLevel = levelLine?.let { NumberParser.parseBalance(it.text)?.toInt() },
                fullFrameLevelLine = levelLine,
            )
        }
    }

    /**
     * Rows that were found by title but whose level, price or currency did not
     * read. The device uses this to re-read those fields from an upscaled crop
     * instead of lowering the acceptance gate: a wall row stays UNCERTAIN until
     * its level is actually readable.
     */
    fun incompleteRows(
        lines: List<OcrLine>,
        frameHeight: Int,
        config: Config = Config(),
        levelForQuantity: ((Int) -> Int?)? = null,
        frameWidth: Int = 0,
        cardDividerYs: List<Int> = emptyList(),
        currencyAt: (OcrBox) -> String? = { null }
    ): List<RowGap> {
        if (frameHeight <= 0) return emptyList()
        val rows = wallRowsOf(lines, config, frameWidth, frameHeight, cardDividerYs)
        return rows.mapIndexedNotNull { index, row ->
            val candidate = rowCandidate(row, index, config, currencyAt, levelForQuantity, frameWidth)
                ?: return@mapIndexedNotNull null
            val titleBox = row.title.box ?: return@mapIndexedNotNull null
            // Badge OCR is always an independent evidence source. Re-read when
            // no badge level was read yet (unless a conflict already resolved both).
            val needLevel = candidate.level <= 0 && candidate.levelConflict == null
            val needPrice = candidate.price <= 0L
            val needCurrency = candidate.currency == UNKNOWN_CURRENCY
            if (!needLevel && !needPrice && !needCurrency) return@mapIndexedNotNull null
            RowGap(
                title = candidate.title ?: row.title.text,
                titleBox = titleBox,
                needLevel = needLevel,
                needPrice = needPrice,
                needCurrency = needCurrency
            )
        }
    }

    /**
     * The level badge of a list row: a small number in the bottom-left corner of
     * the building/wall icon to the LEFT of [titleBox], spanning from the title
     * line down into the lower half of the row card.
     *
     * Bounded on the left by [minLeftX] (or the right-hand menu panel edge) so a
     * cropped badge re-read never wanders onto village background numbers.
     */
    @JvmOverloads
    fun levelBadgeRegion(titleBox: OcrBox, minLeftX: Int = 0): OcrBox {
        val h = titleBox.height.coerceAtLeast(8)
        val right = (titleBox.left - (h * 0.2f).toInt()).coerceAtLeast(1)
        val desiredLeft = (titleBox.left - (h * 6.0f).toInt()).coerceAtLeast(minLeftX.coerceAtLeast(0))
        val left = minOf(desiredLeft, (right - h).coerceAtLeast(0))
        val top = (titleBox.centerY - (h * 0.75f).toInt()).coerceAtLeast(0)
        val bottom = titleBox.centerY + (h * 2.8f).toInt()
        return OcrBox(left, top, right, bottom)
    }

    /**
     * The price area of a list row: extends to the panel's right edge (or wide
     * enough for multi-digit grouped prices like `5 000 000`) and down into the
     * lower half of the row card where prices sit beneath short titles like `Wall x 30`.
     */
    @JvmOverloads
    fun priceRegion(titleBox: OcrBox, maxRightX: Int = 0): OcrBox {
        val h = titleBox.height.coerceAtLeast(8)
        val left = (titleBox.right + (h * 0.2f).toInt()).coerceAtLeast(0)
        val right = if (maxRightX > left + 16) maxRightX else left + (h * 24f).toInt()
        val top = (titleBox.centerY - (h * 0.75f).toInt()).coerceAtLeast(0)
        val bottom = titleBox.centerY + (h * 2.8f).toInt()
        return OcrBox(left, top, right, bottom)
    }

    /**
     * The bottom builder strip of the frame: the row of `free/total` badges and
     * icons under the list. Used for a second, upscaled OCR pass when the first
     * pass read fewer than two badges — a missed left-most badge is what made
     * the list view report the laboratory's `1/1` as the builder count.
     */
    fun builderStripRegion(frameWidth: Int, frameHeight: Int): OcrBox {
        if (frameWidth <= 0 || frameHeight <= 0) return OcrBox(0, 0, 1, 1)
        val left = (frameWidth * STRIP_LEFT_FRACTION).toInt().coerceIn(0, frameWidth - 1)
        val top = (frameHeight * STRIP_TOP_FRACTION).toInt().coerceIn(0, frameHeight - 1)
        return OcrBox(left, top, frameWidth, frameHeight)
    }



    private data class WallRow(val lines: List<OcrLine>, val title: OcrLine)

    /** Left bound of the right-hand Buildings & Heroes panel for panel-scoped row grouping. */
    fun panelLeftBound(lines: List<OcrLine>, frameWidth: Int, frameHeight: Int): Int {
        if (frameWidth <= 0) return 0
        // Landscape Clash displays the Buildings & Heroes panel on the right half;
        // portrait or full-width synthetic test layouts start across the full width.
        if (frameHeight > 0 && frameWidth <= frameHeight) return 0
        val menu = WallMenu.inspect(lines, frameHeight, frameWidth)
        val headerBox = menu.headerBox
        if (headerBox != null && headerBox.centerX < (frameWidth * MIN_PANEL_LEFT_FRACTION).toInt()) {
            return 0
        }
        return if (headerBox != null) {
            (headerBox.left - maxOf((frameWidth * 0.09f).toInt(), headerBox.height * 5))
                .coerceIn((frameWidth * MIN_PANEL_LEFT_FRACTION).toInt(), (frameWidth * MAX_PANEL_LEFT_FRACTION).toInt())
        } else {
            (frameWidth * MIN_PANEL_LEFT_FRACTION).toInt()
        }
    }

    /** Every visual row whose title is a real `Wall x N` label inside the list panel. */
    private fun wallRowsOf(
        lines: List<OcrLine>,
        config: Config,
        frameWidth: Int = 0,
        frameHeight: Int = 0,
        cardDividerYs: List<Int> = emptyList()
    ): List<WallRow> {
        val withBox = lines.filter { it.box != null && it.text.isNotBlank() }
        if (withBox.isEmpty()) return emptyList()
        val scoped = scopeToListPanel(withBox, frameWidth, frameHeight)
        if (scoped.isEmpty()) return emptyList()
        return visualRows(scoped, config, cardDividerYs).mapNotNull { row ->
            val titles = row.filter { isWallTitle(it.text, config) }
            if (titles.size == 1) {
                WallRow(row, titles.single())
            } else if (titles.isEmpty()) {
                val titleIdx = row.indexOfFirst { normalize(it.text).contains("wall") }
                if (titleIdx >= 0) {
                    val combined = combineTitleFragments(row, titleIdx)
                    if (isWallTitle(combined, config)) {
                        WallRow(row, row[titleIdx].copy(text = combined))
                    } else null
                } else null
            } else {
                null
            }
        }
    }

    /**
     * Restricts candidate clustering to the right-hand Buildings & Heroes panel
     * when [frameWidth] is known so village timers and left-side overlays never
     * mix into row badges or titles.
     */
    private fun scopeToListPanel(
        lines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int
    ): List<OcrLine> {
        if (frameWidth <= 0) return lines
        val panelLeft = panelLeftBound(lines, frameWidth, frameHeight)
        val menu = WallMenu.inspect(lines, frameHeight, frameWidth)
        val headerBottom = if (menu.headerDetected && menu.listTop > 0) menu.listTop else 0
        val stripTop = if (frameHeight > 0) (frameHeight * BUILDER_BAR_TOP_FRACTION).toInt() else Int.MAX_VALUE
        return lines.filter { line ->
            val box = line.box ?: return@filter false
            box.centerX >= panelLeft &&
                box.top < stripTop &&
                (headerBottom <= 0 || box.bottom > headerBottom)
        }
    }

    /**
     * Rebuilds a split `Wall x N` label by starting from the line that carries
     * "wall" and appending/prepending continuation lines: a short digit count
     * (1-4 digits), a bare "x", or "xN". Lines that are clearly prices (5+ digits)
     * or level badges on the wrong side stop the chain.
     */
    private fun combineTitleFragments(row: List<OcrLine>, titleIdx: Int): String {
        val norm = { i: Int -> normalize(row[i].text) }
        val titleBox = row[titleIdx].box
        val titleCenterX = titleBox?.centerX ?: Int.MAX_VALUE
        var combined = norm(titleIdx)

        // Extend forward: continuation lines to the right of the title word.
        for (j in (titleIdx + 1)..row.lastIndex) {
            val box = row[j].box
            val next = norm(j)
            if (isTitleContinuation(next) && (box?.centerX ?: Int.MAX_VALUE) >= titleCenterX) {
                combined += next
            } else {
                break
            }
        }
        // Extend backward: only continuation lines NOT to the left of the title
        // (a badge sits left of the title and must never be part of the label).
        for (j in (titleIdx - 1) downTo 0) {
            val box = row[j].box
            val prev = norm(j)
            if (isTitleContinuation(prev) && (box?.centerX ?: 0) >= titleCenterX) {
                combined = prev + combined
            } else {
                break
            }
        }
        return combined
    }

    /** True when a normalized line could continue a split `Wall x N` label. */
    private fun isTitleContinuation(norm: String): Boolean =
        (norm.all { it.isDigit() } && norm.length in 1..4) ||
            norm == "x" ||
            Regex("^x\\d{1,4}$").matches(norm)

    /**
     * Groups OCR lines into visual rows by the gap BETWEEN their boxes.
     *
     * Centre distance is the wrong measure: the level badge, the `Wall x N` title
     * and the price share one list entry but their centres can be a full line
     * height apart, so a centre-anchored rule tears one row into three and the
     * price ends up in a row of its own (the "0 identified, 5 uncertain" panel).
     * Two boxes belong to the same entry when they are separated by less than a
     * fraction of the median line height; adjacent entries have a real gap.
     *
     * The total row height is capped as well, so a chain of boxes that all touch
     * cannot swallow the next entry. The gap is scaled from the frame's own text
     * height, not the frame size, so the same rule holds on the 1360x612
     * reference frames and on a 2720x1224 device frame.
     */
    /**
     * Groups OCR lines into visual card rows inside the panel.
     *
     * Uses detected dark card dividers when available plus calibrated intra-card
     * gap tolerance ([ROW_EDGE_GAP_FACTOR]) so stacked cards without an intermediate
     * timer line (e.g., `Wall x 30` above `5 000 000` and badge `17`) stay in
     * one card while adjacent cards (`Crafting Station` above, `Grand Warden`
     * below) remain cleanly separated.
     */
    private fun visualRows(
        lines: List<OcrLine>,
        config: Config,
        cardDividerYs: List<Int> = emptyList()
    ): List<List<OcrLine>> {
        val sorted = lines.sortedWith(compareBy({ it.box!!.top }, { it.box!!.left }))
        if (sorted.isEmpty()) return emptyList()
        val heights = sorted.map { it.box!!.height }.sorted()
        val median = heights[heights.size / 2].toFloat().coerceAtLeast(8f)
        val gap = (median * ROW_EDGE_GAP_FACTOR).coerceAtLeast(8f)
        val maxSpan = (median * MAX_ROW_SPAN_FACTOR).coerceAtLeast(28f)
        val sortedDividers = cardDividerYs.sorted()

        val rows = ArrayList<MutableList<OcrLine>>()
        var current = mutableListOf<OcrLine>()
        var rowTop = 0
        var rowBottom = 0
        var currentHeader: OcrLine? = null
        var hasPriceLine = false
        for (line in sorted) {
            val box = line.box!!
            val crossesDivider = current.isNotEmpty() && sortedDividers.any { div ->
                div in (rowBottom - 1)..(box.top + 1) ||
                    (div > current.maxOf { it.box!!.centerY } && div < box.centerY)
            }
            val lineHeader = isRowCardTitle(line, config)
            val newHeaderBelowCompletedCard = current.isNotEmpty() &&
                currentHeader != null &&
                lineHeader &&
                box.top > (currentHeader.box!!.bottom + 2) &&
                (hasPriceLine || isWallTitle(line.text, config) || isWallTitle(currentHeader.text, config))
            val fits = current.isNotEmpty() &&
                !crossesDivider &&
                !newHeaderBelowCompletedCard &&
                box.top <= rowBottom + gap &&
                (maxOf(rowBottom, box.bottom) - minOf(rowTop, box.top)) <= maxSpan
            if (current.isEmpty() || !fits) {
                if (current.isNotEmpty()) rows += current
                current = mutableListOf(line)
                rowTop = box.top
                rowBottom = box.bottom
                currentHeader = if (lineHeader) line else null
                hasPriceLine = isPriceLike(line, config)
            } else {
                rowTop = minOf(rowTop, box.top)
                rowBottom = maxOf(rowBottom, box.bottom)
                current += line
                if (currentHeader == null && lineHeader) currentHeader = line
                if (isPriceLike(line, config)) hasPriceLine = true
            }
        }
        if (current.isNotEmpty()) rows += current
        return rows
    }

    private fun isRowCardTitle(line: OcrLine, config: Config): Boolean {
        val text = line.text.trim()
        if (text.isEmpty()) return false
        if (isWallTitle(text, config)) return true
        val norm = normalize(text)
        if (isTitleContinuation(norm)) return false
        if (norm.contains("wall") && norm.length <= 6) return false
        if (NumberParser.parseBalance(text) != null) return false
        if (DURATION_PATTERN.matches(text)) return false
        return text.count { it.isLetter() } >= 3
    }

    private fun isPriceLike(line: OcrLine, config: Config): Boolean =
        (NumberParser.parseBalance(line.text) ?: 0L) >= config.minPrice

    /** One wall row → a candidate, or null when the row has no usable geometry. */
    private fun rowCandidate(
        row: WallRow,
        rowIndex: Int,
        config: Config,
        currencyAt: (OcrBox) -> String?,
        levelForQuantity: ((Int) -> Int?)? = null,
        frameWidth: Int = 0
    ): WallCandidate? {
        val titleBox = row.title.box ?: return null
        val numbers = row.lines
            .mapNotNull { line ->
                val cleaned = cleanPriceArtifact(line.text)
                NumberParser.parseBalance(cleaned)?.let { Num(line, it) }
            }
            .filter { it.line !== row.title }

        val count = COUNT.find(row.title.text.lowercase())?.groupValues?.get(1)?.toIntOrNull()
        val countFragments = numbers.filter { isCountFragment(it, row.title, count) }
        val implausiblePrices = numbers.filter { n ->
            countFragments.none { it === n } && n.value > config.maxPrice
        }
        val pricePool = numbers.filter { n ->
            countFragments.none { it === n } && n.value in config.minPrice..config.maxPrice
        }
        val price = if (implausiblePrices.isNotEmpty()) {
            // An implausible wall price (e.g. neighbor building cost or icon-inflated 40M)
            // competing alongside or instead of a valid price keeps the card UNCERTAIN.
            null
        } else {
            pickPrice(pricePool, titleBox)
        }
        val currency = price?.line?.box?.let(currencyAt)?.takeIf { it.isNotBlank() }
        val badgeLevel = pickLevel(numbers, countFragments, price, titleBox, config, frameWidth)
        val profileLevel = count?.let { levelForQuantity?.invoke(it) }

        var levelConflict: String? = null
        val level: Int?
        if (badgeLevel != null && profileLevel != null && badgeLevel != profileLevel) {
            level = null
            levelConflict = "level conflict: badge L$badgeLevel disagrees with profile L$profileLevel for ×$count"
        } else {
            level = badgeLevel
        }

        val profileNote = profileLevel?.let { "; profile suggests L$it" }.orEmpty()
        val detail = when {
            levelConflict != null -> levelConflict
            level != null && price == null ->
                "Wall detected — L$level${count?.let { " ×$it" } ?: ""} — price unknown"
            level != null && currency == null ->
                "Wall detected — L$level${count?.let { " ×$it" } ?: ""} — currency unknown"
            level != null && profileLevel == level ->
                "badge & profile agree (L$level)"
            level == null && count != null && price == null ->
                "Wall detected — quantity ×$count readable — price unknown$profileNote"
            level == null && count != null ->
                "Wall detected — quantity ×$count readable — level unknown$profileNote"
            level == null -> "wall row incomplete$profileNote"
            else -> null
        }

        // A row with two price-sized numbers, implausible icon-inflated prices,
        // or conflicting level sources stays UNCERTAIN; partial rows preserve what was read.
        val ambiguousPrice = (price == null && (pricePool.isNotEmpty() || implausiblePrices.isNotEmpty()))
        val state = when {
            levelConflict != null || ambiguousPrice -> WallRowState.UNCERTAIN
            level != null && price != null && currency != null -> WallRowState.IDENTIFIED
            level != null || count != null -> WallRowState.PARTIAL
            else -> WallRowState.UNCERTAIN
        }
        return WallCandidate(
            id = buildString {
                append("wall:")
                append(normalize(row.title.text))
                append(":L${level ?: 0}")
                append(":C${count ?: -1}")
                append(":P${price?.value ?: 0L}")
                append(':')
                append(currency ?: "unknown")
                if (level == null) append(":I$rowIndex")
            },
            level = level ?: 0,
            price = price?.value ?: 0L,
            currency = currency ?: "unknown",
            listIndex = rowIndex,
            confidence = when (state) {
                WallRowState.IDENTIFIED -> 0.9f
                WallRowState.PARTIAL -> 0.35f
                WallRowState.UNCERTAIN -> 0.1f
            },
            count = count,
            title = row.title.text.trim(),
            state = state,
            levelConflict = levelConflict,
            identityDetail = detail
        )
    }

    /**
     * The actual price line: the one price-sized number in the row. If several
     * price-sized numbers remain (for example a discounted and a struck-through
     * price on the same row) the row is ambiguous and no price is returned.
     */
    private fun pickPrice(pool: List<Num>, titleBox: OcrBox): Num? {
        if (pool.isEmpty()) return null
        if (pool.size == 1) return pool.single()
        val rightOfTitle = pool.filter { (it.line.box?.centerX ?: 0) > titleBox.centerX }
        // Exactly one price-sized number to the right of the title is the price.
        if (rightOfTitle.size == 1) return rightOfTitle.single()
        // Two competing right-hand prices (or none and several elsewhere) are
        // ambiguous. Never guess one of them for the actual upgrade cost.
        return null
    }

    /** The level badge: a 1–2 digit number in the icon column left of the title, never price/count/village text. */
    private fun pickLevel(
        numbers: List<Num>,
        countFragments: List<Num>,
        price: Num?,
        titleBox: OcrBox,
        config: Config,
        frameWidth: Int = 0
    ): Int? = pickLevelLine(numbers, countFragments, price, titleBox, config, frameWidth)
        ?.let { NumberParser.parseBalance(it.text)?.toInt() }

    private fun pickLevelLine(
        numbers: List<Num>,
        countFragments: List<Num>,
        price: Num?,
        titleBox: OcrBox,
        config: Config,
        frameWidth: Int = 0
    ): OcrLine? {
        val h = titleBox.height.coerceAtLeast(8)
        val minIconLeft = if (frameWidth > 0) {
            titleBox.left - maxOf((h * 6.5f).toInt(), (frameWidth * 0.08f).toInt())
        } else {
            Int.MIN_VALUE
        }
        val candidates = numbers.filter { n ->
            val box = n.line.box ?: return@filter false
            n.line !== price?.line &&
                countFragments.none { it === n } &&
                n.value in config.minLevel.toLong()..config.maxLevel.toLong() &&
                n.line.text.count { it.isDigit() } in 1..2 &&
                box.centerX >= minIconLeft
        }
        if (candidates.isEmpty()) return null
        val leftOfTitle = candidates.filter { (it.line.box?.centerX ?: 0) < titleBox.left }
        val pool = leftOfTitle.ifEmpty {
            candidates.filter { (it.line.box?.centerX ?: 0) < titleBox.centerX }
        }
        if (pool.isEmpty()) return null
        val sorted = pool.sortedBy {
            abs((it.line.box?.centerY ?: 0) - titleBox.centerY)
        }
        val best = sorted.first()
        val bestDistance = abs((best.line.box?.centerY ?: 0) - titleBox.centerY)
        val rival = sorted.drop(1).firstOrNull {
            it.value != best.value &&
                abs((it.line.box?.centerY ?: 0) - titleBox.centerY) == bestDistance
        }
        return if (rival == null) best.line else null
    }

    /**
     * A number that is actually the "x N" wall count rather than a price. The
     * count is normally inside the title, but OCR sometimes emits it as a
     * separate line to the right of "Wall x".
     */
    private fun isCountFragment(n: Num, title: OcrLine, count: Int?): Boolean {
        val box = n.line.box ?: return false
        val titleBox = title.box ?: return false
        if (count != null && n.value == count.toLong() && box.centerX >= titleBox.centerX) {
            return true
        }
        val text = normalize(title.text)
        return (text.endsWith("x") || text.endsWith("×")) &&
            box.centerX >= titleBox.right &&
            n.value <= 9_999L
    }

    /**
     * True only for a real wall-group title: `Wall x N`, tolerant of OCR
     * confusions in the word "Wall" (Wal1, WaII, Wail). Everything else that
     * happens to contain "wall" — a ring upgrade, a wall-breaker troop, the
     * bare word "Walls" — is excluded before the regex is even tried.
     */
    private fun isWallTitle(text: String, config: Config): Boolean {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return false
        if (config.excludedTitles.any { normalized.contains(it) }) return false
        return WALL_TITLE.matches(normalized)
    }

    private fun normalize(text: String): String =
        text.lowercase().replace('×', 'x').filter { it.isLetterOrDigit() }

    /**
     * `Wall x N` with OCR tolerance in the word Wall only:
     * `wallx317`, `wal1x12`, `waiix4`, `wailx3`. The count must be present and
     * numeric; a title that lost its number is not a wall row.
     */
    private val WALL_TITLE = Regex("^wa[l1i]{1,3}x(\\d{1,4})$")

    /** The "x 317" part of a "Wall x 317" label: how many walls sit in the group. */
    private val COUNT = Regex("[x×]\\s*(\\d{1,4})")

    /** Maximum plausible Clash home-village wall level, blocking hero levels and timers like `23` or `66`. */
    const val MAX_WALL_LEVEL = 19

    /** Maximum plausible single-wall upgrade cost, guarding against trailing currency-icon OCR artifacts like 40,000,000. */
    const val MAX_WALL_UPGRADE_PRICE = 15_000_000L

    /**
     * Strips isolated trailing 'O'/'o'/'0' glyph noise emitted when ML Kit reads
     * the circular Elixir/Gold icon next to a space/comma-grouped price (e.g., "4 000 000 O" -> "4 000 000").
     */
    internal fun cleanPriceArtifact(raw: String): String {
        val match = GROUPED_WITH_TRAILING_ICON_ARTIFACT.matchEntire(raw.trim()) ?: return raw
        return match.groupValues[1]
    }

    private val GROUPED_WITH_TRAILING_ICON_ARTIFACT =
        Regex("""^(\d{1,3}(?:[\s\u00A0,']+\d{3})+)\s+[Oo0]$""")

    /** Box-to-box gap, as a multiple of the frame's median line height, that still belongs to one card. */
    private const val ROW_EDGE_GAP_FACTOR = 1.45f

    /** Hard cap on one visual card's height, so touching boxes cannot chain across entries. */
    private const val MAX_ROW_SPAN_FACTOR = 4.5f

    private const val MIN_PANEL_LEFT_FRACTION = 0.55f
    private const val MAX_PANEL_LEFT_FRACTION = 0.68f
    private const val BUILDER_BAR_TOP_FRACTION = 0.855f

    private val DURATION_PATTERN = Regex("""^\d+\s*[dhm](\s+\d+\s*[hms])?$""", RegexOption.IGNORE_CASE)

    /** Builder strip starts this far across the frame (right-edge HUD). */
    /**
     * The builder-strip crop region, as shares of the frame size. Public so the
     * read-only diagnostic can record the exact region the second OCR pass
     * used instead of a drifting copy of the numbers.
     */
    const val STRIP_LEFT_FRACTION = 0.65f

    /** ...and this far down; measured at 0.71-0.78 on the reference frames. */
    const val STRIP_TOP_FRACTION = 0.68f

    /** Currency value used when the price icon could not be read. */
    private const val UNKNOWN_CURRENCY = "unknown"

    private class Num(val line: OcrLine, val value: Long)
}
