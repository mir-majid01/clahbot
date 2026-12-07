package com.clahbot.walls

import com.clahbot.ocr.OcrBox
import com.clahbot.ocr.OcrLine
import kotlin.math.abs

/**
 * Controlled top-to-bottom scanning of the Buildings & Heroes list.
 *
 * The scanner must never scroll blindly: the list is only scanned when the
 * `Buildings & Heroes` header is actually detected on the captured frame.
 * Each viewport is read independently by [WallDiscovery] (so a row's price can
 * only come from that same row), then [merge] folds the viewports together.
 *
 * Header reading is tolerant but never blind: the title may arrive on one OCR
 * line or split into a `Buildings` line and a `Heroes` line in the same band,
 * and OCR variants of "Buildings" are accepted. Only the top of the frame is
 * considered, and every failure carries the raw top-band text in
 * [State.headerDetail] so the scanner can log which check failed instead of
 * silently retrying.
 *
 * Overlapping viewports repeat rows. A row group is identified by its title,
 * level, count, price and currency; when the same group is seen twice the
 * higher confidence reading wins and the original list position is kept. A
 * viewport that adds no new row means the list did not move — the bottom (or a
 * failed scroll) — so the loop stops instead of capturing forever.
 */
object WallMenu {

    /** Hard cap on captured viewports; accommodates long wall lists at 40% scroll travel. */
    const val MAX_VIEWPORTS = 24

    /**
     * How many viewports in a row may be read without a single wall row before
     * the scan stops.
     *
     * Removed from the bottom rule on purpose: the scan used to stop when the
     * first viewport held no wall, which is why a list that starts with
     * suggested upgrades never scrolled to its real bottom. The bottom is now
     * detected only by two consecutive scrolls that leave the list signature
     * unchanged ([com.clahbot.walls.AutoWallsScanner]), so a wall-free top
     * still scrolls. Kept as the diagnostic threshold logged per viewport.
     */
    const val EMPTY_VIEWPORT_WARNING = 2

    /**
     * Independent evidence that the Buildings & Heroes list is open.
     *
     * The header OCR is a single, fragile read: the real device recordings show
     * a plainly visible menu reported as "list not detected" (the top-band read
     * missed "Buildings & Heroes") and a menu mid-scan reported as "header
     * disappeared" while the list was still on screen. One OCR miss must never
     * mean "the menu is closed", so the decision is taken from four independent
     * signals and the log names which ones fired.
     */
    data class Evidence(
        /** The panel caption was read, tolerantly ("Buildigs", "Buildngs", ...). */
        val headerText: Boolean = false,
        /** Wall row titles ("Wall x 30") anywhere on the frame. */
        val wallTitles: Int = 0,
        /** Right-hand list cards: a title line with a price line in its band. */
        val rowCards: Int = 0,
        /** Text lines inside the right-hand list panel. */
        val rightPanelLines: Int = 0,
        /** A close/back control read in the panel's top-right corner. */
        val closeControl: Boolean = false,
    ) {
        /**
         * Strong structural proof that the list panel is on screen, independent
         * of the caption OCR. Two stacked title+price cards cannot appear
         * anywhere but an open list panel.
         */
        val structurallyOpen: Boolean get() = rowCards >= MIN_ROW_CARDS

        /** Any evidence at all that this is the open list. */
        val any: Boolean get() = headerText || wallTitles > 0 || structurallyOpen || closeControl

        /** Why the evidence counts as open, in the order the panel was read. */
        fun describe(): String {
            val parts = buildList {
                add("headerText=$headerText")
                add("wallTitles=$wallTitles")
                add("rowCards=$rowCards")
                add("panelLines=$rightPanelLines")
                add("closeControl=$closeControl")
            }
            return parts.joinToString(" ")
        }
    }

    data class State(
        val headerDetected: Boolean,
        val scanEnabled: Boolean,
        /** Why scanning is refused, or null when it is allowed. */
        val reason: String? = null,
        /** First pixel row below the header, where list rows start. */
        val listTop: Int = 0,
        /** Last pixel row that belongs to the list. */
        val listBottom: Int = 0,
        /**
         * Raw text of the top band that was inspected for the header. The
         * scanner logs this on every failed attempt so a refusal can be
         * explained without guessing.
         */
        val headerDetail: String = "",
        /**
         * The box of the header text that anchored this inspection — the
         * panel's own caption. It is the only MEASURED evidence of where the
         * list panel starts horizontally, so the scroll geometry
         * ([WallListTraversal.measurePanel]) derives its x band from it instead
         * of assuming a fraction of the screen width. Null when the inspection
         * anchored on a wall title instead of the header.
         */
        val headerBox: OcrBox? = null,
        /** The independent signals behind [scanEnabled]. */
        val evidence: Evidence = Evidence(),
        /**
         * Confidence that the list panel is visually open, 0..1. The scanner
         * may only abort a traversal when this is low AND the screen changed
         * confidently; an OCR miss alone can never abort.
         */
        val menuConfidence: Float = 0f,
    )

    /**
     * Inspects a captured frame for the list panel.
     *
     * The caption read is attempted first (it is the cleanest anchor when it
     * works), then independent structural evidence decides. `scanEnabled` is
     * true when ANY strong evidence is present, so a single OCR miss on a
     * plainly visible menu no longer refuses the scan or aborts it mid-way.
     *
     * @param frameWidth frame width in pixels, used to isolate the right-hand
     *   list panel. When 0 the evidence degrades to the whole frame and never
     *   invents rows.
     */
    fun inspect(lines: List<OcrLine>, frameHeight: Int, frameWidth: Int = 0): State {
        val limit = if (frameHeight > 0) {
            (frameHeight * HEADER_TOP_FRACTION).toInt().coerceAtLeast(1)
        } else {
            Int.MAX_VALUE
        }
        val top = lines
            .filter { it.box != null && it.text.isNotBlank() && it.box!!.centerY <= limit }
            .sortedBy { it.box!!.centerY }
        val detail = top.map { it.text.trim().take(24) }.take(12)
            .joinToString(" | ")
            .ifEmpty { "(no text in the top band)" }

        val heights = (if (top.isNotEmpty()) top else lines.filter { it.box != null })
            .map { it.box!!.height }
            .sorted()
        val medianHeight = if (heights.isEmpty()) 24f else heights[heights.size / 2].toFloat()
        val bandGap = (medianHeight * HEADER_LINE_GAP).coerceAtLeast(36f)

        val single = top
            .filter { isBuildings(it.text) && isHeroes(it.text) }
            .minByOrNull { it.box!!.centerY }

        val header: List<OcrLine> = if (single != null) {
            listOf(single)
        } else {
            // The header can be OCR'd as two words on two lines ("Buildings"
            // and "Heroes" tabs). They must sit in the same band; a "Heroes"
            // heading elsewhere on the screen is not the list header.
            val buildings = top.firstOrNull { isBuildings(it.text) && !isHeroes(it.text) }
            val heroes = buildings?.let { b ->
                top.firstOrNull {
                    it !== b &&
                        isHeroes(it.text) &&
                        abs(it.box!!.centerY - b.box!!.centerY) <= bandGap
                }
            }
            if (buildings != null && heroes != null) listOf(buildings, heroes) else emptyList()
        }

        // ---- independent structural evidence --------------------------------
        val rightLines = lines.filter { line ->
            val box = line.box ?: return@filter false
            line.text.isNotBlank() &&
                (frameWidth <= 0 || box.centerX >= frameWidth * RIGHT_PANEL_LEFT_FRACTION)
        }
        val wallTitles = lines.count { line ->
            line.box != null && WALL_TITLE.matches(normalize(line.text))
        }
        val rowCards = countRowCards(rightLines)
        val closeControl = detectCloseControl(rightLines, frameWidth, frameHeight)
        val evidence = Evidence(
            headerText = header.isNotEmpty(),
            wallTitles = wallTitles,
            rowCards = rowCards,
            rightPanelLines = rightLines.size,
            closeControl = closeControl,
        )

        if (header.isNotEmpty()) {
            val top1 = header.minOf { it.box!!.top }.coerceAtLeast(0)
            val bottom = header.maxOf { it.box!!.bottom }
            val headerBox = OcrBox(
                header.minOf { it.box!!.left }.coerceAtLeast(0),
                top1,
                header.maxOf { it.box!!.right },
                bottom,
            )
            return State(
                headerDetected = true,
                scanEnabled = true,
                listTop = bottom.coerceAtLeast(0),
                listBottom = frameHeight.coerceAtLeast(bottom),
                headerDetail = "header read at y=$top1..$bottom from [$detail]",
                headerBox = headerBox,
                evidence = evidence,
                menuConfidence = 0.95f,
            )
        }

        // The caption was missed. A `Wall x N` title is unambiguous proof that
        // the list is open, and so are the list's own stacked row cards. Neither
        // can appear anywhere else on the village screen.
        val panelBox = panelBoxOf(rightLines)
        if (evidence.any) {
            // The wall row is the measured start of the list. The panel box can
            // include a "Suggested upgrades" caption above the first row, so it
            // is only the fallback when no wall title was read this frame.
            val wallTitleTop = lines.firstOrNull {
                it.box != null && WALL_TITLE.matches(normalize(it.text))
            }?.box?.top
            val anchorTop = wallTitleTop ?: panelBox?.top ?: 0
            val fallbackListTop = (anchorTop - medianHeight.toInt()).coerceAtLeast(0)
            val confidence = when {
                evidence.structurallyOpen && evidence.wallTitles > 0 -> 0.90f
                evidence.structurallyOpen -> 0.85f
                evidence.wallTitles > 0 -> 0.70f
                else -> 0.55f
            }
            return State(
                headerDetected = false,
                scanEnabled = true,
                listTop = fallbackListTop,
                listBottom = frameHeight.coerceAtLeast(anchorTop),
                headerDetail = "header unreadable; menu visually confirmed by " +
                    "structure [${evidence.describe()}] top-band=[$detail]",
                // The row cards are the only measured horizontal evidence of
                // the panel on this frame, so they anchor the swipe band.
                headerBox = panelBox,
                evidence = evidence,
                menuConfidence = confidence,
            )
        }

        return State(
            headerDetected = false,
            scanEnabled = false,
            reason = "Buildings & Heroes list not detected - open the wall list, " +
                "then tap Scan screen again",
            headerDetail = "menu not detected [${evidence.describe()}] top-band=[$detail]",
            evidence = evidence,
            menuConfidence = 0f,
        )
    }

    /**
     * Counts stacked list cards in the right-hand panel: a band that holds both
     * a title-shaped line (letters) and a price-shaped number (four or more
     * digits). This is deliberately structural — it does not need the caption,
     * a level badge or a readable wall title.
     */
    private fun countRowCards(rightLines: List<OcrLine>): Int {
        if (rightLines.isEmpty()) return 0
        val sorted = rightLines
            .filter { it.box != null }
            .sortedBy { it.box!!.centerY }
        if (sorted.isEmpty()) return 0
        val heights = sorted.map { it.box!!.height }.sorted()
        val median = (heights[heights.size / 2]).coerceAtLeast(8)
        val bandGap = (median * ROW_CARD_BAND_FACTOR).toInt().coerceAtLeast(16)
        val bands = mutableListOf<MutableList<OcrLine>>()
        for (line in sorted) {
            val current = bands.lastOrNull()
            val sameBand = current?.lastOrNull()?.let {
                abs(it.box!!.centerY - line.box!!.centerY) <= bandGap
            } ?: false
            if (sameBand) current!!.add(line) else bands += mutableListOf(line)
        }
        return bands.count { band ->
            val hasTitle = band.any { isTitleShaped(it.text) }
            val hasPrice = band.any { PRICE_SHAPED.containsMatchIn(it.text) }
            hasTitle && hasPrice
        }
    }

    /** A line that looks like a row title, not a bare number or badge. */
    private fun isTitleShaped(text: String): Boolean {
        val letters = text.count { it.isLetter() }
        return letters >= 2
    }

    /**
     * The measured horizontal/vertical extent of the right-hand panel, from the
     * lines that were actually read inside it. Used as the scroll anchor when
     * the caption itself was missed.
     */
    private fun panelBoxOf(rightLines: List<OcrLine>): OcrBox? {
        val boxes = rightLines.mapNotNull { it.box }
        if (boxes.isEmpty()) return null
        return OcrBox(
            left = boxes.minOf { it.left },
            top = boxes.minOf { it.top },
            right = boxes.maxOf { it.right },
            bottom = boxes.maxOf { it.bottom },
        )
    }

    /** A close / back control read in the panel's top-right area. */
    private fun detectCloseControl(
        rightLines: List<OcrLine>,
        frameWidth: Int,
        frameHeight: Int,
    ): Boolean {
        if (frameWidth <= 0 || frameHeight <= 0) return false
        return rightLines.any { line ->
            val box = line.box ?: return@any false
            val text = normalize(line.text)
            val isControl = text == "x" || text == "close" || text == "back" ||
                line.text.trim() == "×"
            isControl &&
                box.centerX >= frameWidth * CLOSE_CONTROL_RIGHT_FRACTION &&
                box.centerY <= frameHeight * CLOSE_CONTROL_TOP_FRACTION
        }
    }

    data class Merge(
        /** Every distinct wall row seen so far, in list order. */
        val rows: List<WallCandidate>,
        /** Rows this viewport added that were not already known. */
        val added: Int,
        /** No new row appeared: the list is at its end or did not move. */
        val atBottom: Boolean
    )

    /**
     * Folds one viewport's rows into the rows already collected.
     *
     * Duplicate removal is by wall-group identity (title + level + count +
     * price + currency), not by screen position: positions change with every
     * scroll, the identity does not.
     */
    fun merge(existing: List<WallCandidate>, incoming: List<WallCandidate>): Merge {
        val rows = existing.toMutableList()
        var added = 0
        for (candidate in incoming) {
            val index = rows.indexOfFirst { sameGroup(it, candidate) }
            if (index < 0) {
                rows += candidate.copy(listIndex = rows.size)
                added++
            } else {
                rows[index] = reconcileSameGroup(rows[index], candidate)
            }
        }
        return Merge(
            rows = rows,
            added = added,
            atBottom = existing.isNotEmpty() && added == 0
        )
    }

    private fun reconcileSameGroup(current: WallCandidate, incoming: WallCandidate): WallCandidate {
        if (current.price > 0L && incoming.price > 0L && current.price != incoming.price) {
            val currentPlausible = current.price <= WallDiscovery.MAX_WALL_UPGRADE_PRICE
            val incomingPlausible = incoming.price <= WallDiscovery.MAX_WALL_UPGRADE_PRICE
            val winner = when {
                currentPlausible && !incomingPlausible -> current
                incomingPlausible && !currentPlausible -> incoming
                incoming.confidence > current.confidence -> incoming
                else -> current
            }
            return winner.copy(
                listIndex = current.listIndex,
                count = current.count ?: incoming.count,
                title = current.title ?: incoming.title,
            )
        }
        val preferred = if (incoming.confidence > current.confidence) incoming else current
        return preferred.copy(
            listIndex = current.listIndex,
            count = current.count ?: incoming.count,
            title = current.title ?: incoming.title,
            price = preferred.price.takeIf { it > 0L } ?: current.price.takeIf { it > 0L } ?: incoming.price,
            currency = preferred.currency.takeIf { it != UNKNOWN_CURRENCY }
                ?: current.currency.takeIf { it != UNKNOWN_CURRENCY }
                ?: incoming.currency,
        )
    }

    /**
     * True when both candidates describe the same wall group. An unreadable
     * level is never merged (two unknown rows could be different walls), and a
     * missing count on ONE side is tolerated because OCR often drops it — but
     * when both sides lack the count the rows stay distinct: two count-less
     * rows at the same level and price can genuinely be two different walls,
     * and merging them collapsed the scan into a false "bottom reached".
     *
     * When BOTH rows carry identical level, normalized title, matching known
     * count, and compatible currency, they are the same physical `Wall x N` row
     * even if one viewport suffered a price OCR spike (e.g. 4,000,000 vs 40,000,000).
     */
    private fun sameGroup(a: WallCandidate, b: WallCandidate): Boolean {
        if (a.level <= 0 || b.level <= 0) return a.id == b.id
        if (a.level != b.level) return false
        if (a.currency != b.currency &&
            a.currency != UNKNOWN_CURRENCY && b.currency != UNKNOWN_CURRENCY
        ) {
            return false
        }
        val aTitle = a.title?.let { normalize(it) }
        val bTitle = b.title?.let { normalize(it) }
        if (aTitle != null && bTitle != null && aTitle != bTitle) return false
        if (a.count == null && b.count == null) return false
        val sameKnownStack = a.count != null && b.count != null && a.count == b.count &&
            (aTitle == null || bTitle == null || aTitle == bTitle)
        if (!sameKnownStack && a.price > 0L && b.price > 0L && a.price != b.price) return false
        return a.count == b.count || a.count == null || b.count == null
    }

    internal fun looksLikeHeader(text: String): Boolean =
        isBuildings(text) && isHeroes(text)

    internal fun looksLikeBuildingsPart(text: String): Boolean = isBuildings(text)
    internal fun looksLikeHeroesPart(text: String): Boolean = isHeroes(text)

    private fun isBuildings(text: String): Boolean {
        val normalized = normalize(text)
        // OCR variants seen on the real device: "buildings", "buildigs",
        // "buildngs", "buldings". The minimum length keeps the HOME screen's
        // bare "Build" hammer label from being read as the panel caption.
        return (normalized.startsWith("build") && normalized.length >= MIN_BUILDINGS_LENGTH) ||
            normalized.startsWith("buld")
    }

    private fun isHeroes(text: String): Boolean = normalize(text).contains("hero")

    private fun normalize(text: String): String =
        text.lowercase().replace('×', 'x').filter { it.isLetterOrDigit() }

    /**
     * The same strict `Wall x N` identity [WallDiscovery] uses. Duplicated here
     * on purpose: [WallMenu] must be able to recognise a wall title without
     * depending on the discovery pass, and both must stay in step.
     */
    private val WALL_TITLE = Regex("^wa[l1i]{1,3}x(\\d{1,4})$")

    /**
     * Ordered list-content signature of one frame: the normalized text of every
     * OCR line below the `Buildings & Heroes` header (or of the whole frame
     * when the header is not visible). Two frames captured after a scroll
     * attempt with equal signatures show the same content at the same positions
     * — the list did not move, which is the only honest "bottom" signal.
     */
    fun listSignature(lines: List<OcrLine>, frameHeight: Int): List<String> {
        val listTop = inspect(lines, frameHeight)
            .takeIf { it.scanEnabled }
            ?.listTop
            ?.takeIf { it > 0 }
        return lines.mapNotNull { line ->
            val box = line.box
            if (listTop != null && (box == null || box.top < listTop)) return@mapNotNull null
            normalize(line.text)
        }.filter { it.isNotEmpty() }
    }

    /** True when two frames' list content is identical (the list did not move). */
    fun framesUnchanged(previous: List<String>, next: List<String>): Boolean =
        previous == next && previous.isNotEmpty()

    /**
     * Only the top of the frame can hold the list header. The home HUD, the
     * bottom builder strip and the list rows themselves are never candidates.
     */
    private const val HEADER_TOP_FRACTION = 0.30f

    /** Two split header lines must sit within this multiple of the median line height. */
    private const val HEADER_LINE_GAP = 2.5f

    /** Currency value used when the price (and therefore the icon) was unreadable. */
    private const val UNKNOWN_CURRENCY = "unknown"

    // ---- structural panel evidence (Round 3.5 "Next Update") ---------------

    /** Minimum normalized length for a buildings caption ("buildings", "buildigs"). */
    private const val MIN_BUILDINGS_LENGTH = 6

    /** Cards needed before the panel is accepted from structure alone. */
    const val MIN_ROW_CARDS = 2

    /**
     * The right-hand list panel starts at roughly 55 % of the landscape frame.
     * Left of this is the village map, which never holds row cards.
     */
    private const val RIGHT_PANEL_LEFT_FRACTION = 0.50f

    /** Two lines within this multiple of the median height share a card band. */
    private const val ROW_CARD_BAND_FACTOR = 1.6f

    /** A price-shaped number: four or more digits, with grouping separators. */
    private val PRICE_SHAPED = Regex("\\d{4,}|\\d{1,3}(?:[ ,.]\\d{3})+")

    /** A close control sits in the far top-right corner of the panel. */
    private const val CLOSE_CONTROL_RIGHT_FRACTION = 0.80f
    private const val CLOSE_CONTROL_TOP_FRACTION = 0.18f
}
